package tw.captions.app.engine

/**
 * What the engine list shows for each engine. Numbers come from the Taiwan-accent benchmarks
 * (docs/benchmark-engines.md); keep them in this one place so they are easy to update.
 */
data class EngineInfo(
    val id: String,
    val name: String,
    /** One line under the name: what it is good for and what it needs. */
    val subtitle: String,
    val offline: Boolean,
    val paid: Boolean = false,
    val speakerTags: Boolean = false,
    val recommended: Boolean = false,
    /** Offline engines: model packs that must be downloaded first. */
    val packs: List<ModelStore.Pack> = emptyList(),
    /** Cloud engines: needs an API key from the user (see settings). */
    val needsKey: Boolean = false,
)

object EngineCatalog {
    val ALL = listOf(
        EngineInfo(
            SherpaOnnxEngine.Variant.X160.id, "離線＋說話者",
            "不用網路、免費，約 1 秒出字，會標示 A／B／C 說話者。台灣腔錯字率約 12%。",
            offline = true, speakerTags = true, recommended = true,
            packs = SherpaOnnxEngine.Variant.X160.packs,
        ),
        EngineInfo(
            SherpaOnnxEngine.Variant.X480.id, "離線＋說話者（省電）",
            "準確度和上面相同、運算量約一半，但字慢約 0.1 秒出現。適合較舊的手機。",
            offline = true, speakerTags = true,
            packs = SherpaOnnxEngine.Variant.X480.packs,
        ),
        EngineInfo(
            AzureSpeechEngine.ID, "Azure 雲端",
            "台灣腔最準（錯字率約 5%），約 1.3 秒出字，會標示說話者。需要網路和你自己的 Azure 金鑰，按使用時間計費。",
            offline = false, paid = true, speakerTags = true, needsKey = true,
        ),
        EngineInfo(
            DUAL_ID, "雙軌：離線＋Azure",
            "手機先出字（約 1 秒），Azure 聽完整句後換成較準的字，說話者用離線的 A／B／C。需要離線模型、網路和 Azure 金鑰，按使用時間計費；斷線或超過上限時只用離線。",
            offline = false, paid = true, speakerTags = true, needsKey = true,
        ),
    )

    /** 雙軌 (ADR-048): the offline engine on screen, Azure replacing finished lines. */
    const val DUAL_ID = "dual-azure"

    fun byId(id: String): EngineInfo? = ALL.firstOrNull { it.id == id }

    val DEFAULT_ID: String = SherpaOnnxEngine.Variant.X160.id
}
