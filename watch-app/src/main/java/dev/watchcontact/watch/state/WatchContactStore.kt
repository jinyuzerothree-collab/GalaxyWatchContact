package dev.watchcontact.watch.state

import androidx.compose.runtime.Immutable
import com.hdz.wearcontrol.HeadsetSnapshot
import dev.watchcontact.protocol.FusionDevice
import dev.watchcontact.protocol.FusionSnapshot
import dev.watchcontact.protocol.IslandCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Immutable
data class WatchUiState(
    val phoneLinked: Boolean = false,
    val phoneName: String = "小米手机",
    val phoneBattery: Int = -1,
    val phoneFusionHookActive: Boolean = false,
    val fusionDevices: List<FusionDevice> = emptyList(),
    val cards: List<IslandCard> = emptyList(),
    val buds: HeadsetSnapshot = HeadsetSnapshot(),
    val budsDriverNote: String = "未连接耳机",
    val screenShareActive: Boolean = false,
    val ringingPhone: Boolean = false,
    val ringingWatch: Boolean = false,
    val lastStatusNote: String = "等待连接手机伴侣",
    val mediaPlaying: Boolean = false,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaArtB64: String = "",
    val mediaPositionMs: Long = 0L,
    val mediaDurationMs: Long = 0L,
    val mediaUpdatedAt: Long = 0L,
    val phoneVolumePct: Int = -1,
    val ultraPowerSaveActive: Boolean = false,
    val frozenAppCount: Int = 0
)

/**
 * 手表端全局响应式状态仓库（服务层写入，Wear Material 3 UI 只读订阅）。
 */
object WatchContactStore {
    private val _state = MutableStateFlow(WatchUiState())
    val state: StateFlow<WatchUiState> = _state.asStateFlow()

    fun setLinked(linked: Boolean, note: String = "") {
        _state.update {
            it.copy(
                phoneLinked = linked,
                lastStatusNote = note.ifBlank { if (linked) "已连接手机伴侣" else "等待连接手机伴侣" }
            )
        }
    }

    fun applyFusionSnapshot(snapshot: FusionSnapshot) {
        _state.update {
            it.copy(
                phoneName = snapshot.phoneName.ifBlank { it.phoneName },
                phoneBattery = snapshot.phoneBattery,
                phoneFusionHookActive = snapshot.fusionHookActive,
                fusionDevices = snapshot.devices,
                mediaPlaying = snapshot.mediaPlaying,
                mediaTitle = snapshot.mediaTitle,
                mediaArtist = snapshot.mediaArtist,
                mediaArtB64 = snapshot.mediaArtB64.ifBlank { if (snapshot.mediaTitle == it.mediaTitle) it.mediaArtB64 else "" },
                mediaPositionMs = snapshot.mediaPositionMs,
                mediaDurationMs = snapshot.mediaDurationMs,
                mediaUpdatedAt = if (snapshot.mediaUpdatedAt > 0L) snapshot.mediaUpdatedAt else System.currentTimeMillis(),
                phoneVolumePct = if (snapshot.phoneVolumePct in 0..100) snapshot.phoneVolumePct else it.phoneVolumePct
            )
        }
    }

    fun upsertCard(card: IslandCard) {
        _state.update { cur ->
            val filtered = cur.cards.filterNot { it.id == card.id }
            cur.copy(cards = (listOf(card) + filtered).take(20))
        }
    }

    fun removeCard(id: String) {
        _state.update { cur ->
            cur.copy(cards = cur.cards.filterNot { it.id == id })
        }
    }

    fun cardById(id: String): IslandCard? = _state.value.cards.firstOrNull { it.id == id }

    fun deviceById(id: String): FusionDevice? = _state.value.fusionDevices.firstOrNull { it.id == id }

    fun updateBuds(snapshot: HeadsetSnapshot, driverNote: String? = null) {
        _state.update {
            it.copy(
                buds = snapshot,
                budsDriverNote = driverNote ?: it.budsDriverNote
            )
        }
    }

    fun setBudsDriverNote(note: String) {
        _state.update { it.copy(budsDriverNote = note) }
    }

    fun setScreenShareActive(active: Boolean) {
        _state.update { it.copy(screenShareActive = active) }
    }

    fun setRingingPhone(ringing: Boolean) {
        _state.update { it.copy(ringingPhone = ringing) }
    }

    fun setRingingWatch(ringing: Boolean) {
        _state.update { it.copy(ringingWatch = ringing) }
    }

    fun setStatusNote(note: String) {
        _state.update { it.copy(lastStatusNote = note) }
    }

    fun setPowerSaveState(active: Boolean, frozenCount: Int) {
        _state.update {
            it.copy(
                ultraPowerSaveActive = active,
                frozenAppCount = frozenCount
            )
        }
    }
}
