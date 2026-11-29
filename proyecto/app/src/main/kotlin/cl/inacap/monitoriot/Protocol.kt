package cl.inacap.monitoriot

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal enum class Role(val wireId: Int) {
    NODE(1),
    PANEL(2);

    val peer: Role
        get() = if (this == NODE) PANEL else NODE
}

internal sealed interface Message {
    data object Ready : Message
    data object Heartbeat : Message
    data class Reading(val state: BlindState) : Message
    data class Command(val value: BlindCommand) : Message
    data class Confirmed(val command: BlindCommand, val state: BlindState) : Message
    data class Rejected(val command: BlindCommand, val state: BlindState) : Message
}

internal class SecureChannel private constructor(
    private val role: Role,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val key: SecretKey,
) {
    private var sent = 0L
    private var received = 0L

    /** One caller writes and one caller reads. Neither direction shares a nonce. */
    fun send(message: Message) {
        val cipher = cipher(Cipher.ENCRYPT_MODE, role, sent)
        val frame = cipher.doFinal(encode(message))
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
        sent++
    }

    fun receive(): Message {
        val size = input.readInt()
        if (size !in 17..23) throw IOException("Longitud de trama inválida.")
        val frame = ByteArray(size)
        input.readFully(frame)
        val cipher = cipher(Cipher.DECRYPT_MODE, role.peer, received)
        val message = decode(cipher.doFinal(frame))
        received++
        return message
    }

    private fun cipher(mode: Int, sender: Role, sequence: Long): Cipher {
        if (sequence < 0) throw IOException("Sesión agotada.")
        val nonce = ByteBuffer.allocate(12).putInt(sender.wireId).putLong(sequence).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
        }
    }

    companion object {
        private const val PROTOCOL = 0x4D494F33
        private const val CHALLENGE_LENGTH = 16
        private const val SENSOR_MISSING = 101
        private const val SENSOR_INVALID = 102

        fun open(
            role: Role,
            input: DataInputStream,
            output: DataOutputStream,
            code: CharArray,
        ): SecureChannel {
            require(code.size == 6 && code.all { it in '0'..'9' })
            val local = ByteArray(CHALLENGE_LENGTH).also(SecureRandom()::nextBytes)
            output.writeInt(PROTOCOL)
            output.writeByte(role.wireId)
            output.write(local)
            output.flush()

            if (input.readInt() != PROTOCOL || input.readUnsignedByte() != role.peer.wireId) {
                throw IOException("El dispositivo no usa el protocolo o el rol esperado.")
            }
            val remote = ByteArray(CHALLENGE_LENGTH)
            input.readFully(remote)
            val salt = if (role == Role.NODE) local + remote else remote + local
            val channel = SecureChannel(role, input, output, deriveKey(code, salt))
            channel.send(Message.Ready)
            if (channel.receive() != Message.Ready) throw IOException("Confirmación de enlace inválida.")
            return channel
        }

        private fun deriveKey(code: CharArray, salt: ByteArray): SecretKey {
            val spec = PBEKeySpec(code, salt, 120_000, 256)
            try {
                val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).encoded
                return try {
                    SecretKeySpec(raw, "AES")
                } finally {
                    raw.fill(0)
                }
            } finally {
                spec.clearPassword()
            }
        }

        private fun encode(message: Message): ByteArray = when (message) {
            Message.Ready -> byteArrayOf(1)
            Message.Heartbeat -> byteArrayOf(2)
            is Message.Reading -> byteArrayOf(3) + encodeState(message.state)
            is Message.Command -> byteArrayOf(4) + encodeCommand(message.value)
            is Message.Confirmed -> byteArrayOf(5) + encodeCommand(message.command) + encodeState(message.state)
            is Message.Rejected -> byteArrayOf(6) + encodeCommand(message.command) + encodeState(message.state)
        }

        private fun decode(payload: ByteArray): Message {
            val type = payload.firstOrNull()?.toInt()
            return when {
                type == 1 && payload.size == 1 -> Message.Ready
                type == 2 && payload.size == 1 -> Message.Heartbeat
                type == 3 && payload.size == 5 -> Message.Reading(decodeState(payload, 1))
                type == 4 && payload.size == 3 -> Message.Command(decodeCommand(payload, 1))
                type == 5 && payload.size == 7 ->
                    Message.Confirmed(decodeCommand(payload, 1), decodeState(payload, 3))
                type == 6 && payload.size == 7 ->
                    Message.Rejected(decodeCommand(payload, 1), decodeState(payload, 3))
                else -> throw IOException("Mensaje inválido.")
            }
        }

        private fun encodeState(state: BlindState) = byteArrayOf(
            when (val sample = state.sample) {
                is LightSample.Valid -> sample.percent
                LightSample.Missing -> SENSOR_MISSING
                LightSample.Invalid -> SENSOR_INVALID
            }.toByte(),
            state.threshold.toByte(),
            (if (state.automatic) 1 else 0).toByte(),
            (if (state.open) 1 else 0).toByte(),
        )

        private fun decodeState(payload: ByteArray, offset: Int): BlindState {
            val sample = when (val code = payload[offset].toInt()) {
                in 0..100 -> LightSample.Valid(code)
                SENSOR_MISSING -> LightSample.Missing
                SENSOR_INVALID -> LightSample.Invalid
                else -> throw IOException("Lectura de luz inválida en el enlace.")
            }
            val threshold = payload[offset + 1].toInt()
            val automatic = payload[offset + 2].toInt()
            val open = payload[offset + 3].toInt()
            if (threshold !in 10..90 || automatic !in 0..1 || open !in 0..1) {
                throw IOException("Estado de persiana inválido.")
            }
            val state = BlindState(sample, threshold, automatic == 1, open == 1)
            if (state.sensorFault && (!state.automatic || state.open)) {
                throw IOException("El estado sin sensor debe ser automático y cerrado.")
            }
            if (state.automatic && state.open != state.belowThreshold) {
                throw IOException("La posición automática no coincide con la lectura.")
            }
            return state
        }

        private fun encodeCommand(command: BlindCommand): ByteArray = when (command) {
            is BlindCommand.Manual -> byteArrayOf(1, (if (command.open) 1 else 0).toByte())
            BlindCommand.Automatic -> byteArrayOf(2, 0)
            is BlindCommand.Threshold -> {
                require(command.percent in 10..90)
                byteArrayOf(3, command.percent.toByte())
            }
        }

        private fun decodeCommand(payload: ByteArray, offset: Int): BlindCommand {
            val type = payload[offset].toInt()
            val value = payload[offset + 1].toInt()
            return when {
                type == 1 && value in 0..1 -> BlindCommand.Manual(value == 1)
                type == 2 && value == 0 -> BlindCommand.Automatic
                type == 3 && value in 10..90 -> BlindCommand.Threshold(value)
                else -> throw IOException("Comando inválido.")
            }
        }
    }
}
