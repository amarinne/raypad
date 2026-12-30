package com.ez.flipperremote.ir.external

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.ez.flipperremote.ir.IrBurst
import com.ez.flipperremote.ir.IrSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class DetectedFlipperBle(
    val name: String,
    val address: String,
    val isConnected: Boolean,
)

/**
 * Flipper Zero Bluetooth Low Energy (BLE) Serial RPC IR transmitter.
 *
 * Connects to a paired Flipper Zero over the Flipper BLE Serial GATT service
 * (`8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000`), uploads a temporary `.ir` file over
 * length-delimited Protobuf RPC (`PB.Main`), opens the Flipper `Infrared` app in
 * `RPC` mode, loads the file, and triggers IR transmission.
 *
 * Reuses a warm session across back-to-back taps (repeating the same signal in a
 * single RPC frame) and automatically exits the Flipper RPC screen after an idle
 * period or when the app backgrounds.
 */
class FlipperBleIrTransmitter(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val bluetoothManager: BluetoothManager?
        get() = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val txMutex = Mutex()
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionEpoch = AtomicLong(0L)

    @Volatile
    private var activeSession: BleRpcSession? = null

    @Volatile
    private var lastVerifiedAddress: String? = null

    @Volatile
    private var idleCleanupJob: Job? = null

    fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun isBluetoothEnabled(): Boolean =
        runCatching { bluetoothManager?.adapter?.isEnabled == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun findFlipperDevice(preferredAddress: String? = lastVerifiedAddress): DetectedFlipperBle? {
        if (!hasBluetoothPermission() || !isBluetoothEnabled()) return null
        val manager = bluetoothManager ?: return null
        val adapter = manager.adapter ?: return null

        val live = activeSession
        if (live != null && live.isAlive()) {
            return DetectedFlipperBle(
                name = live.deviceName,
                address = live.deviceAddress,
                isConnected = true,
            )
        }

        val connectedGatt = runCatching {
            manager.getConnectedDevices(BluetoothProfile.GATT)
        }.getOrDefault(emptyList())
        val connectedFlipper = pickBestFlipperDevice(connectedGatt, preferredAddress)
        if (connectedFlipper != null) {
            return DetectedFlipperBle(
                name = deviceLabel(connectedFlipper),
                address = connectedFlipper.address,
                isConnected = true,
            )
        }

        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val bondedFlipper = pickBestFlipperDevice(bonded, preferredAddress) ?: return null
        return DetectedFlipperBle(
            name = deviceLabel(bondedFlipper),
            address = bondedFlipper.address,
            isConnected = false,
        )
    }

    @SuppressLint("MissingPermission")
    private fun findBluetoothDevice(preferredAddress: String? = lastVerifiedAddress): BluetoothDevice? {
        if (!hasBluetoothPermission() || !isBluetoothEnabled()) return null
        val manager = bluetoothManager ?: return null
        val adapter = manager.adapter ?: return null
        val connected = runCatching {
            manager.getConnectedDevices(BluetoothProfile.GATT)
        }.getOrDefault(emptyList())
        pickBestFlipperDevice(connected, preferredAddress)?.let { return it }
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return pickBestFlipperDevice(bonded, preferredAddress)
    }

    suspend fun transmit(burst: IrBurst, signal: IrSignal? = null): Result<Unit> = withContext(Dispatchers.IO) {
        if (!hasBluetoothPermission()) {
            return@withContext Result.failure(
                IllegalStateException("Bluetooth permission required for Flipper Zero"),
            )
        }
        if (!isBluetoothEnabled()) {
            return@withContext Result.failure(
                IllegalStateException("Turn on Bluetooth to use Flipper Zero"),
            )
        }
        if (burst.patternUs.isEmpty() && signal == null) {
            return@withContext Result.failure(IllegalArgumentException("IR burst is empty"))
        }

        val irPayload = FlipperBleRpcCodec.formatIrFilePayload(burst, signal)
        val device = findBluetoothDevice()
            ?: return@withContext Result.failure(
                IllegalStateException("Pair Flipper Zero in Android Bluetooth settings"),
            )

        sessionEpoch.incrementAndGet()
        txMutex.withLock {
            sessionEpoch.incrementAndGet()
            idleCleanupJob?.cancel()
            idleCleanupJob = null

            val reusedSession = activeSession?.takeIf {
                it.isAlive() && it.deviceAddress.equals(device.address, ignoreCase = true)
            }

            if (reusedSession != null) {
                val firstAttempt = try {
                    transmitOnSession(reusedSession, irPayload)
                } catch (e: CancellationException) {
                    // A cancelled write can leave half a frame on the link, and no idle cleanup is scheduled.
                    closeActiveSessionLocked(sendAppExit = false)
                    throw e
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (firstAttempt.isSuccess) {
                    scheduleIdleCleanup()
                    return@withLock firstAttempt
                }
                // Tear down stale warm session and retry once on a fresh GATT link.
                closeActiveSessionLocked(sendAppExit = false)
            } else if (activeSession != null) {
                closeActiveSessionLocked(sendAppExit = true)
            }

            val freshSession = openSession(device).getOrElse { err ->
                return@withLock Result.failure(err)
            }
            activeSession = freshSession
            lastVerifiedAddress = device.address

            val result = try {
                transmitOnSession(freshSession, irPayload)
            } catch (e: CancellationException) {
                closeActiveSessionLocked(sendAppExit = false)
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }

            if (result.isSuccess || freshSession.isAlive()) {
                scheduleIdleCleanup()
            } else {
                closeActiveSessionLocked(sendAppExit = false)
            }
            result
        }
    }

    fun releaseSessionAsync() {
        idleCleanupJob?.cancel()
        idleCleanupJob = null
        if (activeSession == null) return
        val releaseEpoch = sessionEpoch.get()
        lifecycleScope.launch {
            txMutex.withLock {
                if (shouldReleaseSessionForEpoch(releaseEpoch, sessionEpoch.get())) {
                    closeActiveSessionLocked(sendAppExit = true)
                }
            }
        }
    }

    override fun close() {
        sessionEpoch.incrementAndGet()
        idleCleanupJob?.cancel()
        idleCleanupJob = null
        lifecycleScope.cancel()
        val session = activeSession
        activeSession = null
        session?.close()
    }

    private fun scheduleIdleCleanup() {
        idleCleanupJob?.cancel()
        val scheduledEpoch = sessionEpoch.get()
        idleCleanupJob = lifecycleScope.launch {
            delay(IDLE_SESSION_TIMEOUT_MS)
            txMutex.withLock {
                if (shouldReleaseSessionForEpoch(scheduledEpoch, sessionEpoch.get())) {
                    closeActiveSessionLocked(sendAppExit = true)
                }
            }
        }
    }

    private suspend fun closeActiveSessionLocked(sendAppExit: Boolean) {
        val session = activeSession ?: return
        activeSession = null
        if (sendAppExit && session.isAlive() && session.infraredAppRunning) {
            runCatching {
                session.sendCommand(
                    payload = FlipperBleRpcCodec.encodeAppExitRequest(session.nextCommandId()),
                    timeoutMs = FAST_RPC_TIMEOUT_MS,
                )
            }
        }
        session.close()
    }

    private suspend fun transmitOnSession(
        session: BleRpcSession,
        irPayload: String,
    ): Result<Unit> {
        // Fast path: same signal already loaded in active Infrared RPC session.
        if (session.infraredAppRunning && session.loadedPayload == irPayload) {
            val pressResult = triggerButtonTransmit(session)
            if (pressResult.isSuccess) {
                return Result.success(Unit)
            }
            session.infraredAppRunning = false
            session.loadedPayload = null
        }

        // Flipper's `infrared_scene_rpc.c` only processes `RpcLoadFile` in `InfraredRpcStateIdle`,
        // so exit the currently loaded Infrared RPC instance before uploading/loading a new signal.
        if (session.infraredAppRunning) {
            exitInfraredApp(session)
        }

        val targetPath = uploadIrFile(session, irPayload.toByteArray(StandardCharsets.UTF_8))
            .getOrElse { return Result.failure(it) }

        startInfraredRpcApp(session).getOrElse { return Result.failure(it) }

        val loadResp = session.sendCommand(
            payload = FlipperBleRpcCodec.encodeAppLoadFileRequest(session.nextCommandId(), targetPath),
            timeoutMs = RPC_TIMEOUT_MS,
        ).getOrElse { return Result.failure(it) }

        if (loadResp.status != FlipperBleRpcCodec.STATUS_OK) {
            exitInfraredApp(session)
            return Result.failure(
                IllegalStateException("Flipper failed to load IR signal (${FlipperBleRpcCodec.statusName(loadResp.status)})"),
            )
        }

        val txResult = triggerButtonTransmit(session)
        if (txResult.isSuccess) {
            session.infraredAppRunning = true
            session.loadedPayload = irPayload
        } else {
            exitInfraredApp(session)
        }
        return txResult
    }

    private suspend fun uploadIrFile(session: BleRpcSession, bytes: ByteArray): Result<String> {
        val primaryStatus = writeFileBytes(session, EXT_TX_PATH, bytes)
            .getOrElse { return Result.failure(it) }
        if (primaryStatus == FlipperBleRpcCodec.STATUS_OK) {
            return Result.success(EXT_TX_PATH)
        }
        if (primaryStatus == FlipperBleRpcCodec.STATUS_ERROR_STORAGE_NOT_EXIST) {
            session.sendCommand(
                payload = FlipperBleRpcCodec.encodeStorageMkdirRequest(session.nextCommandId(), EXT_INFRARED_DIR),
                timeoutMs = RPC_TIMEOUT_MS,
            )
            val retryStatus = writeFileBytes(session, EXT_TX_PATH, bytes)
                .getOrElse { return Result.failure(it) }
            if (retryStatus == FlipperBleRpcCodec.STATUS_OK) {
                return Result.success(EXT_TX_PATH)
            }
        }
        if (primaryStatus == FlipperBleRpcCodec.STATUS_ERROR_STORAGE_NOT_READY ||
            primaryStatus == FlipperBleRpcCodec.STATUS_ERROR_STORAGE_NOT_EXIST
        ) {
            val intStatus = writeFileBytes(session, INT_TX_PATH, bytes)
                .getOrElse { return Result.failure(it) }
            if (intStatus == FlipperBleRpcCodec.STATUS_OK) {
                return Result.success(INT_TX_PATH)
            }
            return Result.failure(
                IllegalStateException(
                    "Flipper storage unavailable (${FlipperBleRpcCodec.statusName(intStatus)})",
                ),
            )
        }
        return Result.failure(
            IllegalStateException(
                "Flipper storage write failed (${FlipperBleRpcCodec.statusName(primaryStatus)})",
            ),
        )
    }

    private suspend fun writeFileBytes(
        session: BleRpcSession,
        path: String,
        bytes: ByteArray,
    ): Result<Int> {
        val cmdId = session.nextCommandId()
        val frames = FlipperBleRpcCodec.encodeStorageWriteRequests(
            commandId = cmdId,
            path = path,
            data = bytes,
        )
        val resp = session.sendCommandSequence(cmdId, frames, timeoutMs = WRITE_RPC_TIMEOUT_MS)
            .getOrElse { return Result.failure(it) }
        return Result.success(resp.status)
    }

    private suspend fun startInfraredRpcApp(session: BleRpcSession): Result<Unit> {
        session.drainAppStateEvents()
        var startResp = session.sendCommand(
            payload = FlipperBleRpcCodec.encodeAppStartRequest(session.nextCommandId(), INFRARED_APP_NAME, "RPC"),
            timeoutMs = RPC_TIMEOUT_MS,
        ).getOrElse { return Result.failure(it) }

        if (startResp.status == FlipperBleRpcCodec.STATUS_ERROR_APP_SYSTEM_LOCKED) {
            // Try exiting a stale RPC app once before reporting the screen is locked by another app.
            exitInfraredApp(session)
            session.drainAppStateEvents()
            startResp = session.sendCommand(
                payload = FlipperBleRpcCodec.encodeAppStartRequest(session.nextCommandId(), INFRARED_APP_NAME, "RPC"),
                timeoutMs = RPC_TIMEOUT_MS,
            ).getOrElse { return Result.failure(it) }
        }

        if (startResp.status == FlipperBleRpcCodec.STATUS_ERROR_APP_SYSTEM_LOCKED) {
            return Result.failure(
                IllegalStateException("Close the open app on Flipper Zero and retry"),
            )
        }
        if (startResp.status != FlipperBleRpcCodec.STATUS_OK) {
            return Result.failure(
                IllegalStateException(
                    "Could not open Flipper Infrared app (${FlipperBleRpcCodec.statusName(startResp.status)})",
                ),
            )
        }

        val started = session.awaitAppState(FlipperBleRpcCodec.APP_STATE_STARTED, APP_STATE_TIMEOUT_MS)
        if (!started) {
            return Result.failure(IllegalStateException("Flipper Infrared app timed out starting"))
        }
        session.infraredAppRunning = true
        return Result.success(Unit)
    }

    private suspend fun exitInfraredApp(session: BleRpcSession) {
        session.drainAppStateEvents()
        val exitRes = session.sendCommand(
            payload = FlipperBleRpcCodec.encodeAppExitRequest(session.nextCommandId()),
            timeoutMs = FAST_RPC_TIMEOUT_MS,
        )
        if (exitRes.isSuccess && exitRes.getOrNull()?.status == FlipperBleRpcCodec.STATUS_OK) {
            session.awaitAppState(FlipperBleRpcCodec.APP_STATE_CLOSED, APP_CLOSE_TIMEOUT_MS)
        }
        session.infraredAppRunning = false
        session.loadedPayload = null
    }

    private suspend fun triggerButtonTransmit(session: BleRpcSession): Result<Unit> {
        val pressRelease = session.sendCommand(
            payload = FlipperBleRpcCodec.encodeAppButtonPressReleaseRequest(
                commandId = session.nextCommandId(),
                args = FlipperBleRpcCodec.TX_BUTTON_NAME,
                index = 0,
            ),
            timeoutMs = RPC_TIMEOUT_MS,
        ).getOrElse { return Result.failure(it) }

        if (pressRelease.status == FlipperBleRpcCodec.STATUS_OK) {
            return Result.success(Unit)
        }

        // Older Flipper firmware (< API 0.25) lacks `app_button_press_release_request`;
        // fall back to explicit press + release.
        if (pressRelease.status == FlipperBleRpcCodec.STATUS_ERROR_NOT_IMPLEMENTED ||
            pressRelease.status == FlipperBleRpcCodec.STATUS_ERROR_DECODE
        ) {
            val press = session.sendCommand(
                payload = FlipperBleRpcCodec.encodeAppButtonPressRequest(
                    commandId = session.nextCommandId(),
                    args = FlipperBleRpcCodec.TX_BUTTON_NAME,
                    index = 0,
                ),
                timeoutMs = RPC_TIMEOUT_MS,
            ).getOrElse { return Result.failure(it) }
            if (press.status != FlipperBleRpcCodec.STATUS_OK) {
                return Result.failure(
                    IllegalStateException(
                        "Flipper IR transmit failed (${FlipperBleRpcCodec.statusName(press.status)})",
                    ),
                )
            }
            delay(LEGACY_PRESS_HOLD_MS)
            val release = session.sendCommand(
                payload = FlipperBleRpcCodec.encodeAppButtonReleaseRequest(session.nextCommandId()),
                timeoutMs = RPC_TIMEOUT_MS,
            ).getOrElse { return Result.failure(it) }
            if (release.status != FlipperBleRpcCodec.STATUS_OK) {
                return Result.failure(
                    IllegalStateException(
                        "Flipper IR release failed (${FlipperBleRpcCodec.statusName(release.status)})",
                    ),
                )
            }
            return Result.success(Unit)
        }

        return Result.failure(
            IllegalStateException(
                "Flipper IR transmit failed (${FlipperBleRpcCodec.statusName(pressRelease.status)})",
            ),
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun openSession(device: BluetoothDevice): Result<BleRpcSession> {
        val ready = CompletableDeferred<Result<BleRpcSession>>()
        val label = deviceLabel(device)
        val sessionRef = AtomicReference<BleRpcSession?>(null)
        val negotiatedPayloadSize = AtomicInteger(DEFAULT_CHUNK_SIZE)
        val discoveredStarted = AtomicBoolean(false)
        val closed = AtomicBoolean(false)

        val descriptorWriteAck = AtomicReference<CompletableDeferred<Boolean>?>(null)
        val characteristicReadAck = AtomicReference<CompletableDeferred<ByteArray?>?>(null)
        val characteristicWriteAck = AtomicReference<CompletableDeferred<Boolean>?>(null)

        val decoder = FlipperRpcFrameDecoder()
        val pendingRpc = AtomicReference<Pair<Int, CompletableDeferred<FlipperRpcResponse>>?>(null)
        val appStateChannel = Channel<Int>(capacity = Channel.UNLIMITED)
        val remainingFlowBudget = MutableStateFlow(DEFAULT_OVERFLOW_BUFFER_BYTES)

        fun failInFlight(message: String) {
            descriptorWriteAck.getAndSet(null)?.complete(false)
            characteristicReadAck.getAndSet(null)?.complete(null)
            characteristicWriteAck.getAndSet(null)?.complete(false)
            pendingRpc.getAndSet(null)?.second?.completeExceptionally(IllegalStateException(message))
            remainingFlowBudget.value = -1
            appStateChannel.trySend(-1)
        }

        fun onNotificationBytes(uuid: UUID, value: ByteArray) {
            if (uuid == SERIAL_OVERFLOW_UUID) {
                val replenished = parseOverflowBufferSize(value)
                if (replenished != null && replenished > 0) {
                    remainingFlowBudget.value = replenished
                }
                return
            }
            if (uuid != SERIAL_RX_UUID) return
            val frames = runCatching { decoder.feed(value) }.getOrElse { err ->
                pendingRpc.getAndSet(null)?.second?.completeExceptionally(err)
                return
            }
            for (frame in frames) {
                val resp = FlipperBleRpcCodec.decodeResponse(frame) ?: continue
                resp.appState?.let { state ->
                    if (state == FlipperBleRpcCodec.APP_STATE_CLOSED) {
                        sessionRef.get()?.let { s ->
                            s.infraredAppRunning = false
                            s.loadedPayload = null
                        }
                    }
                    appStateChannel.trySend(state)
                }
                val waiting = pendingRpc.get()
                if (waiting != null && resp.commandId == waiting.first && !resp.hasNext) {
                    if (pendingRpc.compareAndSet(waiting, null)) {
                        waiting.second.complete(resp)
                    }
                }
            }
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    closed.set(true)
                    failInFlight("Flipper Bluetooth disconnected")
                    ready.complete(Result.failure(IllegalStateException("Flipper Bluetooth disconnected")))
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    val requested = runCatching { gatt.requestMtu(PREFERRED_MTU) }.getOrDefault(false)
                    if (!requested && discoveredStarted.compareAndSet(false, true)) {
                        gatt.discoverServices()
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    negotiatedPayloadSize.set((mtu - 3).coerceIn(DEFAULT_CHUNK_SIZE, MAX_CHUNK_SIZE))
                }
                if (discoveredStarted.compareAndSet(false, true)) {
                    gatt.discoverServices()
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    closed.set(true)
                    ready.complete(
                        Result.failure(IllegalStateException("Flipper BLE service discovery failed")),
                    )
                    return
                }
                val service = gatt.getService(SERIAL_SERVICE_UUID)
                val rxChar = service?.getCharacteristic(SERIAL_RX_UUID)
                val txChar = service?.getCharacteristic(SERIAL_TX_UUID)
                val overflowChar = service?.getCharacteristic(SERIAL_OVERFLOW_UUID)
                if (rxChar == null || txChar == null) {
                    closed.set(true)
                    ready.complete(
                        Result.failure(
                            IllegalStateException("Flipper BLE serial service unavailable on $label"),
                        ),
                    )
                    return
                }
                val session = BleRpcSession(
                    deviceName = label,
                    deviceAddress = device.address,
                    gatt = gatt,
                    rxChar = rxChar,
                    txChar = txChar,
                    overflowChar = overflowChar,
                    negotiatedPayloadSize = negotiatedPayloadSize,
                    closed = closed,
                    descriptorWriteAck = descriptorWriteAck,
                    characteristicReadAck = characteristicReadAck,
                    characteristicWriteAck = characteristicWriteAck,
                    pendingRpc = pendingRpc,
                    appStateChannel = appStateChannel,
                    remainingFlowBudget = remainingFlowBudget,
                    failInFlight = ::failInFlight,
                )
                sessionRef.set(session)
                ready.complete(Result.success(session))
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                descriptorWriteAck.getAndSet(null)?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                characteristicWriteAck.getAndSet(null)?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                characteristicReadAck.getAndSet(null)?.complete(
                    if (status == BluetoothGatt.GATT_SUCCESS) value else null,
                )
            }

            @Deprecated("Deprecated in Android 13")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristicReadAck.getAndSet(null)?.complete(
                        if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null,
                    )
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                onNotificationBytes(characteristic.uuid, value)
            }

            @Deprecated("Deprecated in Android 13")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let { onNotificationBytes(characteristic.uuid, it) }
                }
            }
        }

        val gatt = runCatching {
            connectGattLe(device, callback)
        }.getOrNull() ?: return Result.failure(
            IllegalStateException("Could not connect to $label over Bluetooth"),
        )

        val discovered = try {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.await() }
        } catch (e: CancellationException) {
            closed.set(true)
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            throw e
        } catch (t: Throwable) {
            closed.set(true)
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            throw t
        } ?: run {
            closed.set(true)
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            return Result.failure(IllegalStateException("Flipper Bluetooth connection timed out"))
        }

        val session = discovered.getOrElse { err ->
            closed.set(true)
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            return Result.failure(err)
        }

        val configured = try {
            session.configureNotificationsAndFlowControl()
        } catch (e: CancellationException) {
            session.close()
            throw e
        } catch (t: Throwable) {
            session.close()
            throw t
        }
        if (configured.isFailure) {
            session.close()
            return Result.failure(
                configured.exceptionOrNull()
                    ?: IllegalStateException("Could not initialize Flipper BLE serial channel"),
            )
        }
        return Result.success(session)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun connectGattLe(
        device: BluetoothDevice,
        callback: BluetoothGattCallback,
    ): BluetoothGatt? = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)

    private class BleRpcSession(
        val deviceName: String,
        val deviceAddress: String,
        private val gatt: BluetoothGatt,
        private val rxChar: BluetoothGattCharacteristic,
        private val txChar: BluetoothGattCharacteristic,
        private val overflowChar: BluetoothGattCharacteristic?,
        private val negotiatedPayloadSize: AtomicInteger,
        private val closed: AtomicBoolean,
        private val descriptorWriteAck: AtomicReference<CompletableDeferred<Boolean>?>,
        private val characteristicReadAck: AtomicReference<CompletableDeferred<ByteArray?>?>,
        private val characteristicWriteAck: AtomicReference<CompletableDeferred<Boolean>?>,
        private val pendingRpc: AtomicReference<Pair<Int, CompletableDeferred<FlipperRpcResponse>>?>,
        private val appStateChannel: Channel<Int>,
        private val remainingFlowBudget: MutableStateFlow<Int>,
        private val failInFlight: (String) -> Unit,
    ) : Closeable {
        private val commandCounter = AtomicInteger(0)
        private val gattReleased = AtomicBoolean(false)

        @Volatile
        var infraredAppRunning: Boolean = false

        @Volatile
        var loadedPayload: String? = null

        fun isAlive(): Boolean = !closed.get()

        fun nextCommandId(): Int = commandCounter.incrementAndGet()

        fun drainAppStateEvents() {
            while (appStateChannel.tryReceive().isSuccess) {
                // Drain stale state notifications before issuing a new app lifecycle request.
            }
        }

        suspend fun awaitAppState(targetState: Int, timeoutMs: Long): Boolean {
            return withTimeoutOrNull(timeoutMs) {
                while (isAlive()) {
                    val state = appStateChannel.receive()
                    if (state < 0) return@withTimeoutOrNull false
                    if (state == targetState) return@withTimeoutOrNull true
                }
                false
            } == true
        }

        @SuppressLint("MissingPermission")
        suspend fun configureNotificationsAndFlowControl(): Result<Unit> {
            if (!enableNotifications(rxChar)) {
                return Result.failure(
                    IllegalStateException("Could not enable Flipper BLE RX notifications"),
                )
            }
            val flowChar = overflowChar
            if (flowChar != null) {
                val initialBytes = readCharacteristic(flowChar)
                val initialBudget = parseOverflowBufferSize(initialBytes)
                if (initialBudget != null && initialBudget > 0) {
                    remainingFlowBudget.value = initialBudget
                }
                enableNotifications(flowChar)
            }
            return Result.success(Unit)
        }

        suspend fun sendCommand(payload: ByteArray, timeoutMs: Long): Result<FlipperRpcResponse> {
            val cmdId = extractCommandId(payload)
            return sendCommandSequence(cmdId, listOf(payload), timeoutMs)
        }

        suspend fun sendCommandSequence(
            commandId: Int,
            messages: List<ByteArray>,
            timeoutMs: Long,
        ): Result<FlipperRpcResponse> {
            if (!isAlive()) {
                return Result.failure(IllegalStateException("Flipper Bluetooth disconnected"))
            }
            val responseDeferred = CompletableDeferred<FlipperRpcResponse>()
            val pending = commandId to responseDeferred
            pendingRpc.set(pending)
            try {
                for (msg in messages) {
                    val framed = FlipperBleRpcCodec.frameMessage(msg)
                    val writeRes = writeFlowControlled(framed)
                    if (writeRes.isFailure) {
                        return Result.failure(
                            writeRes.exceptionOrNull()
                                ?: IllegalStateException("Flipper Bluetooth write failed"),
                        )
                    }
                }
                val response = withTimeoutOrNull(timeoutMs) { responseDeferred.await() }
                    ?: return Result.failure(IllegalStateException("Flipper Bluetooth response timed out"))
                return Result.success(response)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                return Result.failure(t)
            } finally {
                pendingRpc.compareAndSet(pending, null)
            }
        }

        private suspend fun writeFlowControlled(bytes: ByteArray): Result<Unit> {
            var offset = 0
            val enforceFlowControl = overflowChar != null
            while (offset < bytes.size) {
                if (!isAlive()) {
                    return Result.failure(IllegalStateException("Flipper Bluetooth disconnected"))
                }
                val budget = if (enforceFlowControl) {
                    if (remainingFlowBudget.value == 0) {
                        val replenished = withTimeoutOrNull(FLOW_CONTROL_WAIT_MS) {
                            remainingFlowBudget.first { it != 0 }
                        }
                        if (replenished == null || replenished <= 0 || !isAlive()) {
                            close()
                            return Result.failure(
                                IllegalStateException("Flipper Bluetooth buffer timed out"),
                            )
                        }
                    }
                    val current = remainingFlowBudget.value
                    if (current <= 0) {
                        return Result.failure(IllegalStateException("Flipper Bluetooth disconnected"))
                    }
                    current
                } else {
                    Int.MAX_VALUE
                }
                val chunkLen = minOf(
                    bytes.size - offset,
                    negotiatedPayloadSize.get().coerceAtLeast(DEFAULT_CHUNK_SIZE),
                    budget.coerceAtLeast(1),
                )
                val chunk = bytes.copyOfRange(offset, offset + chunkLen)
                val ok = if (enforceFlowControl) {
                    spendFlowBudget(remainingFlowBudget, chunkLen) { writeCharacteristic(txChar, chunk) }
                } else {
                    writeCharacteristic(txChar, chunk)
                }
                if (!ok) {
                    // Close so a failed write cannot leave remainingFlowBudget desynchronized
                    // with Flipper's bytes_ready_to_receive on the next tap.
                    close()
                    return Result.failure(IllegalStateException("Flipper Bluetooth write failed"))
                }
                offset += chunkLen
            }
            return Result.success(Unit)
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private suspend fun enableNotifications(characteristic: BluetoothGattCharacteristic): Boolean {
            if (!gatt.setCharacteristicNotification(characteristic, true)) return false
            val cccd = characteristic.getDescriptor(CCCD_UUID) ?: return true
            val ack = CompletableDeferred<Boolean>()
            descriptorWriteAck.set(ack)
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(cccd)
            }
            if (!started) {
                descriptorWriteAck.compareAndSet(ack, null)
                return false
            }
            val result = withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { ack.await() }
            descriptorWriteAck.compareAndSet(ack, null)
            return result == true
        }

        @SuppressLint("MissingPermission")
        private suspend fun readCharacteristic(characteristic: BluetoothGattCharacteristic): ByteArray? {
            val ack = CompletableDeferred<ByteArray?>()
            characteristicReadAck.set(ack)
            if (!gatt.readCharacteristic(characteristic)) {
                characteristicReadAck.compareAndSet(ack, null)
                return null
            }
            val result = withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { ack.await() }
            characteristicReadAck.compareAndSet(ack, null)
            return result
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        private suspend fun writeCharacteristic(
            characteristic: BluetoothGattCharacteristic,
            chunk: ByteArray,
        ): Boolean {
            val ack = CompletableDeferred<Boolean>()
            characteristicWriteAck.set(ack)
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    characteristic,
                    chunk,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                characteristic.value = chunk
                gatt.writeCharacteristic(characteristic)
            }
            if (!started) {
                characteristicWriteAck.compareAndSet(ack, null)
                return false
            }
            val result = withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { ack.await() }
            characteristicWriteAck.compareAndSet(ack, null)
            return result == true
        }

        private fun extractCommandId(pbMainBytes: ByteArray): Int {
            val parsed = FlipperBleRpcCodec.decodeResponse(pbMainBytes)
            return parsed?.commandId ?: 0
        }

        @SuppressLint("MissingPermission")
        override fun close() {
            closeLink(
                closed = closed,
                released = gattReleased,
                failInFlight = {
                    failInFlight("Flipper Bluetooth session closed")
                    appStateChannel.close()
                },
                release = {
                    runCatching { gatt.disconnect() }
                    runCatching { gatt.close() }
                },
            )
        }
    }

    companion object {
        val SERIAL_SERVICE_UUID: UUID = UUID.fromString("8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000")
        val SERIAL_RX_UUID: UUID = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e61fe0000")
        val SERIAL_TX_UUID: UUID = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e62fe0000")
        val SERIAL_OVERFLOW_UUID: UUID = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e63fe0000")
        val SERIAL_RESET_UUID: UUID = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e64fe0000")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val INFRARED_APP_NAME = "Infrared"
        private const val EXT_INFRARED_DIR = "/ext/infrared"
        private const val EXT_TX_PATH = "/ext/infrared/.raypad_tx.ir"
        private const val INT_TX_PATH = "/int/.raypad_tx.ir"

        private const val PREFERRED_MTU = 512
        private const val DEFAULT_CHUNK_SIZE = 20
        private const val MAX_CHUNK_SIZE = 509
        private const val DEFAULT_OVERFLOW_BUFFER_BYTES = 1024

        private const val CONNECT_TIMEOUT_MS = 6_000L
        private const val GATT_OP_TIMEOUT_MS = 2_500L
        private const val FLOW_CONTROL_WAIT_MS = 3_000L
        private const val RPC_TIMEOUT_MS = 4_000L
        private const val WRITE_RPC_TIMEOUT_MS = 6_000L
        private const val FAST_RPC_TIMEOUT_MS = 1_500L
        private const val APP_STATE_TIMEOUT_MS = 3_000L
        private const val APP_CLOSE_TIMEOUT_MS = 800L
        private const val LEGACY_PRESS_HOLD_MS = 180L
        private const val IDLE_SESSION_TIMEOUT_MS = 6_000L

        internal fun shouldReleaseSessionForEpoch(scheduledEpoch: Long, currentEpoch: Long): Boolean =
            scheduledEpoch == currentEpoch

        internal fun isFlipperDeviceName(name: String?): Boolean {
            val trimmed = name?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            return trimmed.contains("flipper", ignoreCase = true)
        }

        /**
         * Runs [failInFlight] unless the link already dropped, and always runs [release] once. A link the Flipper
         * drops itself is already [closed], but its GATT client still counts against Android's limit until released.
         */
        internal fun closeLink(
            closed: AtomicBoolean,
            released: AtomicBoolean,
            failInFlight: () -> Unit,
            release: () -> Unit,
        ) {
            if (closed.compareAndSet(false, true)) failInFlight()
            if (released.compareAndSet(false, true)) release()
        }

        internal fun deductFlowBudget(remainingFlowBudget: MutableStateFlow<Int>, chunkLen: Int) {
            remainingFlowBudget.update { cur ->
                if (cur < 0) cur else (cur - chunkLen).coerceAtLeast(0)
            }
        }

        /**
         * Deducts [chunkLen] before [write], because the Flipper can announce its emptied buffer before the write
         * returns. Deducting afterwards would shrink that fresh budget, and since the Flipper only announces again
         * once its own count reaches 0, the next wait would time out.
         */
        internal suspend fun spendFlowBudget(
            remainingFlowBudget: MutableStateFlow<Int>,
            chunkLen: Int,
            write: suspend () -> Boolean,
        ): Boolean {
            deductFlowBudget(remainingFlowBudget, chunkLen)
            return write()
        }

        internal fun parseOverflowBufferSize(bytes: ByteArray?): Int? {
            if (bytes == null || bytes.size < 4) return null
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            val value = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            return value.takeIf { it >= 0 }
        }

        internal fun chunkPayload(payload: ByteArray, chunkSize: Int): List<ByteArray> {
            val safeSize = chunkSize.coerceAtLeast(1)
            val result = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + safeSize, payload.size)
                result.add(payload.copyOfRange(offset, end))
                offset = end
            }
            return result
        }

        @SuppressLint("MissingPermission")
        private fun deviceLabel(device: BluetoothDevice): String =
            runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Flipper Zero"

        @SuppressLint("MissingPermission")
        private fun pickBestFlipperDevice(
            devices: Collection<BluetoothDevice>,
            preferredAddress: String?,
        ): BluetoothDevice? {
            val candidates = devices.filter { dev ->
                val name = runCatching { dev.name }.getOrNull()
                isFlipperDeviceName(name) ||
                    (preferredAddress != null && dev.address.equals(preferredAddress, ignoreCase = true))
            }
            if (candidates.isEmpty()) return null
            if (preferredAddress != null) {
                candidates.firstOrNull { it.address.equals(preferredAddress, ignoreCase = true) }
                    ?.let { return it }
            }
            return candidates.firstOrNull { dev ->
                val type = runCatching { dev.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
                type == BluetoothDevice.DEVICE_TYPE_LE || type == BluetoothDevice.DEVICE_TYPE_DUAL
            } ?: candidates.first()
        }
    }
}
