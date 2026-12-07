package com.novahub.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sign

/** GameStream Gen-7 input packet encoder. The outer 0x0206 message is encrypted by NovaStreamRtspClient. */
internal object GameStreamInput {
    const val INPUT_MESSAGE = 0x0206
    const val MOUSE_CHANNEL = 3
    const val GAMEPAD_CHANNEL = 0x10
    const val UP = 0x0001
    const val DOWN = 0x0002
    const val LEFT = 0x0004
    const val RIGHT = 0x0008
    const val START = 0x0010
    const val BACK = 0x0020
    const val LEFT_STICK = 0x0040
    const val RIGHT_STICK = 0x0080
    const val LEFT_BUMPER = 0x0100
    const val RIGHT_BUMPER = 0x0200
    const val GUIDE = 0x0400
    const val A = 0x1000
    const val B = 0x2000
    const val X = 0x4000
    const val Y = 0x8000

    fun multiController(buttons: Int, leftTrigger: Int, rightTrigger: Int,
                        leftX: Short, leftY: Short, rightX: Short, rightY: Short): ByteArray {
        val out = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.BIG_ENDIAN).putInt(30)
        out.order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x0000000C).putShort(0x001A.toShort())
            .putShort(0).putShort(1).putShort(0x0014.toShort())
            .putShort((buttons and 0xFFFF).toShort())
            .put(leftTrigger.coerceIn(0,255).toByte()).put(rightTrigger.coerceIn(0,255).toByte())
            .putShort(leftX).putShort(leftY).putShort(rightX).putShort(rightY)
            .putShort(0x009C.toShort()).putShort(((buttons ushr 16) and 0xFFFF).toShort())
            .putShort(0x0055.toShort())
        return out.array()
    }

    fun mousePosition(x: Int, y: Int, width: Int, height: Int): ByteArray {
        val w=width.coerceIn(2,32767); val h=height.coerceIn(2,32767)
        val out=ByteBuffer.allocate(18); putHeader(out,0x00000005,10)
        out.order(ByteOrder.BIG_ENDIAN).putShort(x.coerceIn(0,w-1).toShort())
            .putShort(y.coerceIn(0,h-1).toShort()).putShort(0)
            .putShort((w-1).toShort()).putShort((h-1).toShort())
        return out.array()
    }

    fun mouseButton(button:Int, down:Boolean):ByteArray {
        require(button in 1..5)
        val out=ByteBuffer.allocate(9); putHeader(out,if(down) 8 else 9,1); out.put(button.toByte()); return out.array()
    }

    fun verticalScroll(amount:Int):ByteArray {
        val value=amount.coerceIn(Short.MIN_VALUE.toInt(),Short.MAX_VALUE.toInt()).toShort()
        val out=ByteBuffer.allocate(14); putHeader(out,0x0A,6)
        out.order(ByteOrder.BIG_ENDIAN).putShort(value).putShort(value).putShort(0); return out.array()
    }

    fun horizontalScroll(amount:Int):ByteArray {
        val out=ByteBuffer.allocate(10); putHeader(out,0x55000001,2)
        out.order(ByteOrder.BIG_ENDIAN).putShort(amount.coerceIn(-32768,32767).toShort()); return out.array()
    }

    fun keyboard(androidKeyCode:Int, down:Boolean, metaState:Int=0):ByteArray? {
        val vk=windowsVirtualKey(androidKeyCode) ?: return null
        val modifiers=(if(metaState and 0x1!=0) 1 else 0) or
            (if(metaState and 0x1000!=0) 2 else 0) or
            (if(metaState and 0x02!=0) 4 else 0) or
            (if(metaState and 0x10000!=0) 8 else 0)
        val out=ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.BIG_ENDIAN).putInt(10)
        out.order(ByteOrder.LITTLE_ENDIAN).putInt(if(down) 3 else 4).put(0)
            .putShort((0x8000 or vk).toShort()).put(modifiers.toByte()).putShort(0)
        return out.array()
    }


    /** Map committed ASCII text from the Quest IME to GameStream key presses. */
    fun textKey(character: Char): Pair<Int, Int>? {
        val c = character
        if (c in 'a'..'z') return (29 + (c - 'a')) to 0
        if (c in 'A'..'Z') return (29 + (c - 'A')) to 1
        if (c in '0'..'9') return (if (c == '0') 7 else 7 + (c - '0')) to 0
        return when (c) {
            ' ' -> 62 to 0
            '\n', '\r' -> 66 to 0
            '-' -> 69 to 0; '_' -> 69 to 1
            '=' -> 70 to 0; '+' -> 70 to 1
            '[' -> 71 to 0; '{' -> 71 to 1
            ']' -> 72 to 0; '}' -> 72 to 1
            '\\' -> 73 to 0; '|' -> 73 to 1
            ';' -> 74 to 0; ':' -> 74 to 1
            '\'' -> 75 to 0; '"' -> 75 to 1
            '/' -> 76 to 0; '?' -> 76 to 1
            '`' -> 68 to 0; '~' -> 68 to 1
            ',' -> 55 to 0; '<' -> 55 to 1
            '.' -> 56 to 0; '>' -> 56 to 1
            '!' -> 8 to 1; '@' -> 9 to 1; '#' -> 10 to 1; '
        96->A; 97->B; 99->X; 100->Y; 102->LEFT_BUMPER; 103->RIGHT_BUMPER
        106->LEFT_STICK; 107->RIGHT_STICK; 108->START; 109,4->BACK; 110->GUIDE
        19->UP; 20->DOWN; 21->LEFT; 22->RIGHT
        268->UP or LEFT; 269->UP or RIGHT; 270->DOWN or LEFT; 271->DOWN or RIGHT
        else->0
    }

    fun windowsVirtualKey(code:Int):Int?=when {
        code in 29..54 -> 0x41+(code-29)
        code in 7..16 -> if(code==16) 0x39 else 0x30+(code-7)
        else -> when(code) {
            19->0x26; 20->0x28; 21->0x25; 22->0x27; 61->9; 62->0x20
            55->0xBC; 56->0xBE; 68->0xC0; 69->0xBD; 70->0xBB
            71->0xDB; 72->0xDD; 73->0xDC; 74->0xBA; 75->0xDE; 76->0xBF
            66->0x0D; 67->8; 111->0x1B; 59,60->0x10; 113,114->0x11
            57,58->0x12; 92->0x21; 93->0x22; 122->0x24; 123->0x23
            124->0x2D; 112->0x2E; in 131..142->0x70+(code-131); else->null
        }
    }

    fun axisToShort(value:Float,invert:Boolean=false,deadzone:Float=0.12f):Short {
        var v=value.coerceIn(-1f,1f)
        if(abs(v)<=deadzone) v=0f else v=sign(v)*((abs(v)-deadzone)/(1f-deadzone))
        if(invert) v=-v
        return (v*32766f).toInt().coerceIn(-32766,32766).toShort()
    }
    fun triggerToByte(value:Float)=(value.coerceIn(0f,1f)*255f).toInt()
    private fun putHeader(out:ByteBuffer,magic:Int,payloadSize:Int) {
        out.order(ByteOrder.BIG_ENDIAN).putInt(4+payloadSize)
        out.order(ByteOrder.LITTLE_ENDIAN).putInt(magic)
    }
}
 -> 11 to 1
            '%' -> 12 to 1; '^' -> 13 to 1; '&' -> 14 to 1; '*' -> 15 to 1
            '(' -> 16 to 1; ')' -> 7 to 1
            else -> null
        }
    }

    fun androidButtonFlag(keyCode:Int):Int=when(keyCode) {
        96->A; 97->B; 99->X; 100->Y; 102->LEFT_BUMPER; 103->RIGHT_BUMPER
        106->LEFT_STICK; 107->RIGHT_STICK; 108->START; 109,4->BACK; 110->GUIDE
        19->UP; 20->DOWN; 21->LEFT; 22->RIGHT
        268->UP or LEFT; 269->UP or RIGHT; 270->DOWN or LEFT; 271->DOWN or RIGHT
        else->0
    }

    fun windowsVirtualKey(code:Int):Int?=when {
        code in 29..54 -> 0x41+(code-29)
        code in 7..16 -> if(code==16) 0x39 else 0x30+(code-7)
        else -> when(code) {
            19->0x26; 20->0x28; 21->0x25; 22->0x27; 61->9; 62->0x20
            66->0x0D; 67->8; 111->0x1B; 59,60->0x10; 113,114->0x11
            57,58->0x12; 92->0x21; 93->0x22; 122->0x24; 123->0x23
            124->0x2D; 112->0x2E; in 131..142->0x70+(code-131); else->null
        }
    }

    fun axisToShort(value:Float,invert:Boolean=false,deadzone:Float=0.12f):Short {
        var v=value.coerceIn(-1f,1f)
        if(abs(v)<=deadzone) v=0f else v=sign(v)*((abs(v)-deadzone)/(1f-deadzone))
        if(invert) v=-v
        return (v*32766f).toInt().coerceIn(-32766,32766).toShort()
    }
    fun triggerToByte(value:Float)=(value.coerceIn(0f,1f)*255f).toInt()
    private fun putHeader(out:ByteBuffer,magic:Int,payloadSize:Int) {
        out.order(ByteOrder.BIG_ENDIAN).putInt(4+payloadSize)
        out.order(ByteOrder.LITTLE_ENDIAN).putInt(magic)
    }
}
