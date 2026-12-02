import CaptionsCore
import Foundation

/// What the engine list shows. Numbers come from the Taiwan-accent benchmarks
/// (docs/benchmark-engines.md), same text as the Android app's EngineCatalog.
struct EngineInfo: Identifiable {
    let id: String
    let name: String
    let subtitle: String
    let offline: Bool
    let needsKey: Bool
    let recommended: Bool

    static let offlineId = "sherpa-onnx"
    static let azureId = "azure"
    /// 雙軌 (ADR-048): offline captions first, Azure's text replaces finished lines.
    static let dualId = "dual-azure"

    static let all = [
        EngineInfo(id: offlineId, name: "離線＋說話者",
                   subtitle: "不用網路、免費，約 1 秒出字，會標示 A／B／C 說話者。台灣腔錯字率約 12%。",
                   offline: true, needsKey: false, recommended: true),
        EngineInfo(id: azureId, name: "Azure 雲端",
                   subtitle: "台灣腔最準（錯字率約 5%），約 1.3 秒出字，會標示說話者。需要網路和你自己的 Azure 金鑰，按使用時間計費。",
                   offline: false, needsKey: true, recommended: false),
        EngineInfo(id: dualId, name: "雙軌：離線＋Azure",
                   subtitle: "手機先出字（約 1 秒），Azure 聽完整句後換成較準的字，說話者用離線的 A／B／C。需要離線模型、網路和 Azure 金鑰，按使用時間計費；斷線或超過上限時只用離線。",
                   offline: false, needsKey: true, recommended: false),
    ]

    static func byId(_ id: String) -> EngineInfo { all.first { $0.id == id } ?? all[0] }
}

/// A running recognizer that takes 16 kHz mono audio and hands back TranscriptEvents.
/// Audio arrives on the audio thread; events may arrive on any thread.
protocol CaptionEngine: AnyObject {
    func begin(onEvents: @escaping ([TranscriptEvent]) -> Void) throws
    func feed(_ samples: [Float], onEvents: @escaping ([TranscriptEvent]) -> Void)
    func finish(onEvents: @escaping ([TranscriptEvent]) -> Void)
}

extension OfflineEngine: CaptionEngine {
    func begin(onEvents: @escaping ([TranscriptEvent]) -> Void) throws { restartCount() }
}

/// 雙軌 (ADR-048): the same microphone audio goes to the offline engine (shown on screen) and to
/// Azure, whose events go to `onCloudEvents` so the shared DualTrack can replace finished lines.
/// When the cloud stops (error, limit) the offline engine carries on alone.
final class DualEngine: CaptionEngine {
    let offline: OfflineEngine
    private var cloud: AzureEngine?
    private let lock = NSLock()
    private let onCloudEvents: ([TranscriptEvent]) -> Void

    init(offline: OfflineEngine, cloud: AzureEngine, onCloudEvents: @escaping ([TranscriptEvent]) -> Void) {
        self.offline = offline
        self.cloud = cloud
        self.onCloudEvents = onCloudEvents
    }

    private var currentCloud: AzureEngine? {
        lock.lock()
        defer { lock.unlock() }
        return cloud
    }

    func begin(onEvents: @escaping ([TranscriptEvent]) -> Void) throws {
        try offline.begin(onEvents: onEvents)
        do {
            try currentCloud?.begin(onEvents: onCloudEvents)
        } catch {
            onCloudEvents([IosBridgeKt.errorEvent(message: "Azure 無法開始辨識：\(error.localizedDescription)", recoverable: false)])
        }
    }

    func feed(_ samples: [Float], onEvents: @escaping ([TranscriptEvent]) -> Void) {
        offline.feed(samples, onEvents: onEvents)
        currentCloud?.feed(samples, onEvents: onCloudEvents)
    }

    func finish(onEvents: @escaping ([TranscriptEvent]) -> Void) {
        offline.finish(onEvents: onEvents)
        dropCloud()
    }

    /// Stops sending audio to the cloud (and billing for it); the offline engine keeps going.
    func dropCloud() {
        lock.lock()
        let c = cloud
        cloud = nil
        lock.unlock()
        c?.finish(onEvents: { _ in })
    }
}
