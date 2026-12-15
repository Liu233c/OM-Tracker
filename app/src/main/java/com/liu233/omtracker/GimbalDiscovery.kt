package com.liu233.omtracker

import java.util.UUID

enum class GimbalModel(val title: String) {
    OM7P("DJI Osmo Mobile 7P"),
    OM7("DJI Osmo Mobile 7"),
    OM6("DJI Osmo Mobile 6"),
    OMSE("DJI Osmo Mobile SE"),
    UNKNOWN("Osmo Mobile")
}

// Keep the SE wire format as a compatibility baseline until verified on each model.
data class GimbalProfile(
    val model: GimbalModel,
    val service: UUID = bluetoothUuid("fff0"),
    val write: UUID = bluetoothUuid("fff5"),
    val notify: UUID = bluetoothUuid("fff4"),
    val gimbalAddress: Int = BleDuml.ADDR_GIMBAL,
    val trackingCommand: Int = 0x09
) {
    fun canTrack(mtu: Int) = mtu - 3 >= BleDuml.HEADER_LEN + 68 + 2
}

internal fun bluetoothUuid(shortId: String): UUID = UUID.fromString("0000$shortId-0000-1000-8000-00805f9b34fb")

data class GimbalTarget(internal val address: String, val model: GimbalModel, val code: String = "") {
    val label get() = if (code.isEmpty()) model.title else "${model.title} · $code"
}

data class DiscoveredGimbal(val target: GimbalTarget, val lastUsed: Boolean, val signal: String, val verified: Boolean)

object GimbalDeviceMatcher {
    // A Mobile 7 may append a numeric suffix after its six-character body ID.
    private val series7Code = Regex("""([A-Za-z0-9]{6})(?:-\d+)?""")
    private val simpleCode = Regex("[A-Za-z0-9]{1,12}")
    private val pattern = Regex(
        """^(?:DJI[ _-]*)?(?:Osmo[ _-]*Mobile|OM)[ _-]*(7P|7|6|SE)(?:[ _-]+(.+))?$""",
        RegexOption.IGNORE_CASE
    )

    fun identify(address: String, name: String): GimbalTarget? {
        val match = pattern.matchEntire(name.trim()) ?: return null
        val model = GimbalModel.valueOf("OM" + match.groupValues[1].uppercase())
        val suffix = match.groupValues[2]
        val code = when {
            suffix.matches(simpleCode) -> suffix
            model == GimbalModel.OM7 || model == GimbalModel.OM7P ->
                series7Code.matchEntire(suffix)?.groupValues?.get(1).orEmpty()
            else -> ""
        }
        return GimbalTarget(address, model, code)
    }
}

/** One scan round. A later scan response may supply the name missing in the first packet. */
internal class GimbalDiscovery(
    private val lastAddress: String,
    private val known: Map<String, GimbalTarget>,
    val query: String = ""
) {
    private data class Entry(val target: GimbalTarget, val strength: Int, val hasService: Boolean)
    private val entries = mutableMapOf<String, Entry>()

    fun observe(address: String, advertised: String?, cached: String?, rssi: Int, hasService: Boolean): Boolean {
        val name = advertised?.trim().orEmpty().ifEmpty { cached?.trim().orEmpty() }
        val old = entries[address]
        if (query.isNotEmpty() && name != query) return false
        val saved = old?.target ?: known[address]
        val detected = GimbalDeviceMatcher.identify(address, name)
        val target = detected?.takeUnless { it.code.isEmpty() && it.model == saved?.model } ?: saved
            ?: if (query.isNotEmpty()) GimbalTarget(address, GimbalModel.UNKNOWN) else return false
        val strength = when {
            rssi in -64..0 -> 3
            rssi in -79..-65 -> 2
            else -> 1
        }
        val entry = Entry(target, strength, hasService || old?.hasService == true)
        if (old == entry) return false
        entries[address] = entry
        return true
    }

    fun results(): List<DiscoveredGimbal> = entries.values
        .sortedWith(compareByDescending<Entry> { it.target.address == lastAddress }
            .thenByDescending { it.strength }.thenByDescending { it.hasService })
        .map {
            val target = it.target
            val signal = when (it.strength) {
                3 -> "信号强"
                2 -> "信号良好"
                else -> "信号弱"
            }
            DiscoveredGimbal(target, target.address == lastAddress, signal, target.address in known)
        }
}

enum class ScanState { IDLE, SEARCHING, COMPLETE, BLUETOOTH_OFF, PERMISSION_REQUIRED, FAILED }

data class ScanSnapshot(
    val state: ScanState = ScanState.IDLE,
    val devices: List<DiscoveredGimbal> = emptyList(),
    val customSearch: Boolean = false
)

enum class ConnectionPhase { DISCONNECTED, CONNECTING, VERIFYING, READY, RETRY_WAIT }

enum class ShotOrientation(val label: String, val command: Byte) {
    LANDSCAPE("横", 0x01), PORTRAIT("竖", 0x03);

    val opposite get() = if (this == LANDSCAPE) PORTRAIT else LANDSCAPE

    companion object {
        // Use the clamp's roll, independent of display rotation and manual tracking axes.
        fun fromRoll(roll: Float): ShotOrientation? = when (kotlin.math.abs(roll)) {
            in 0f..10f, in 170f..180f -> LANDSCAPE
            in 80f..100f -> PORTRAIT
            else -> null
        }
    }
}

data class ConnectionState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val message: String = "未连接",
    val target: GimbalTarget? = null,
    val canTrack: Boolean = false,
    val switchingTo: ShotOrientation? = null
) {
    val ready get() = phase == ConnectionPhase.READY
    val busy get() = phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.VERIFYING
}
