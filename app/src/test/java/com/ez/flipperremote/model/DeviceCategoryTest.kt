package com.ez.flipperremote.model

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceCategoryTest {
    @Test
    fun infersCommonCategoriesFromTitleAndKind() {
        assertEquals(DeviceCategory.FAN, DeviceCategory.infer(ItemKind.IR, "Senko_DR1608_Fan"))
        assertEquals(DeviceCategory.AC, DeviceCategory.infer(ItemKind.IR, "AC_COOLIX"))
        assertEquals(DeviceCategory.TV, DeviceCategory.infer(ItemKind.IR, "Sony_Bravia_TV"))
        assertEquals(DeviceCategory.AUDIO, DeviceCategory.infer(ItemKind.IR, "Edifier_R1280DB_Speaker"))
        assertEquals(DeviceCategory.LIGHT, DeviceCategory.infer(ItemKind.IR, "Yeelight_RGB_Strip"))
        assertEquals(DeviceCategory.OTHER_IR, DeviceCategory.infer(ItemKind.IR, "LivingRoom_Custom"))
        assertEquals(DeviceCategory.NFC, DeviceCategory.infer(ItemKind.NFC, "Office_Badge"))
        assertEquals(DeviceCategory.FLIPPER_KEYS, DeviceCategory.infer(ItemKind.SUB_GHZ, "Garage_Gate"))
        assertEquals(DeviceCategory.FLIPPER_KEYS, DeviceCategory.infer(ItemKind.RFID, "Lobby_Fob"))
        assertEquals(DeviceCategory.FLIPPER_KEYS, DeviceCategory.infer(ItemKind.I_BUTTON, "Door_iBtn"))
    }

    @Test
    fun mapsCatalogCategoriesToDeviceCategories() {
        assertEquals(DeviceCategory.TV, DeviceCategory.fromCatalogCategory("TVs"))
        assertEquals(DeviceCategory.AC, DeviceCategory.fromCatalogCategory("ACs"))
        assertEquals(DeviceCategory.AC, DeviceCategory.fromCatalogCategory("Air_Conditioners"))
        assertEquals(DeviceCategory.FAN, DeviceCategory.fromCatalogCategory("Fans"))
        assertEquals(DeviceCategory.AUDIO, DeviceCategory.fromCatalogCategory("Audio_and_Video_Receivers"))
        assertEquals(DeviceCategory.LIGHT, DeviceCategory.fromCatalogCategory("LEDs"))
        assertEquals(DeviceCategory.OTHER_IR, DeviceCategory.fromCatalogCategory("Miscellaneous"))
    }
}
