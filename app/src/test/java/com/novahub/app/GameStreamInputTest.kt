package com.novahub.app

import org.junit.Assert.*
import org.junit.Test

class GameStreamInputTest {
    @Test fun controllerPacketHeaderAndMaskAreCorrect() {
        val p=GameStreamInput.multiController(GameStreamInput.A or GameStreamInput.Y,255,128,0x1234,(-0x1234).toShort(),0,32766)
        assertEquals(34,p.size)
        assertArrayEquals(byteArrayOf(0,0,0,30),p.copyOfRange(0,4))
        assertArrayEquals(byteArrayOf(12,0,0,0),p.copyOfRange(4,8))
        assertArrayEquals(byteArrayOf(0x1A,0),p.copyOfRange(8,10))
        assertArrayEquals(byteArrayOf(1,0),p.copyOfRange(12,14))
        assertArrayEquals(byteArrayOf(0x9C.toByte(),0),p.copyOfRange(28,30))
    }
    @Test fun absoluteMousePacketUsesBigEndianCoordinates() {
        val p=GameStreamInput.mousePosition(1919,1079,1920,1080)
        assertEquals(18,p.size)
        assertArrayEquals(byteArrayOf(0,0,0,14),p.copyOfRange(0,4))
        assertArrayEquals(byteArrayOf(5,0,0,0),p.copyOfRange(4,8))
        assertArrayEquals(byteArrayOf(7,127,4,55),p.copyOfRange(8,12))
        assertArrayEquals(byteArrayOf(7,127,4,55),p.copyOfRange(14,18))
    }
    @Test fun mouseButtonAndScrollMagicAreCorrect() {
        assertArrayEquals(byteArrayOf(0,0,0,5,8,0,0,0,1),GameStreamInput.mouseButton(1,true))
        assertEquals(10,GameStreamInput.verticalScroll(120)[4].toInt() and 255)
        assertEquals(0x55,GameStreamInput.horizontalScroll(120)[7].toInt() and 255)
    }
    @Test fun windowsFunctionKeysMapAcrossTheFullRange() {
        assertEquals(0x70, GameStreamInput.windowsVirtualKey(131))
        assertEquals(0x7B, GameStreamInput.windowsVirtualKey(142))
        assertEquals(GameStreamInput.A, GameStreamInput.androidButtonFlag(96))
        assertEquals(GameStreamInput.RIGHT_BUMPER, GameStreamInput.androidButtonFlag(103))
    }

    @Test fun questKeyboardTextMapsLettersDigitsAndPunctuation() {
        assertEquals(29 to 0, GameStreamInput.textKey('a'))
        assertEquals(54 to 1, GameStreamInput.textKey('Z'))
        assertEquals(8 to 0, GameStreamInput.textKey('1'))
        assertEquals(7 to 0, GameStreamInput.textKey('0'))
        assertEquals(69 to 1, GameStreamInput.textKey('_'))
        assertEquals(76 to 1, GameStreamInput.textKey('?'))
        assertEquals(0xBF, GameStreamInput.windowsVirtualKey(76))
        assertEquals(0xDE, GameStreamInput.windowsVirtualKey(75))
        assertNull(GameStreamInput.textKey('\u00e9'))
    }

    @Test fun axisDeadzoneAndInversionWork() {
        assertEquals(0,GameStreamInput.axisToShort(0f).toInt())
        assertEquals(-32766,GameStreamInput.axisToShort(1f,true).toInt())
        assertEquals(255,GameStreamInput.triggerToByte(1f))
    }
}
