import CaptionsCore
import Foundation
import Network
import os
import SwiftUI
import UIKit

/// 延遲紀錄 (ADR-046), same format as Android: one CSV file per listening session in
/// Application Support/latency. Only timings, text lengths and the network type: no caption text,
/// no audio, never uploaded. Writing never stops captions. Used on the main actor.
@MainActor
final class LatencyStore {
    static let shared = LatencyStore()

    private let dir: URL
    private var recorder: LatencyRecorder?
    private var handle: FileHandle?
    private var file: URL?
    private var written = 0
    private var bytes = 0
    private let monitor = NWPathMonitor()
    /// Updated by the path monitor on its own queue; read when a caption arrives.
    private let network = OSAllocatedUnfairLock(initialState: "other")
    private let log = Logger(subsystem: "tw.captions", category: "latency")

    private static let maxSessions = 50
    /// Many hours of captions; a longer session stops logging instead of filling the phone.
    private static let maxFileBytes = 20 * 1024 * 1024

    private init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        dir = base.appendingPathComponent("latency", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let network = self.network
        monitor.pathUpdateHandler = { path in
            let name: String
            if path.status != .satisfied { name = "none" }
            else if path.usesInterfaceType(.wifi) { name = "wifi" }
            else if path.usesInterfaceType(.cellular) { name = "cellular" }
            else if path.usesInterfaceType(.wiredEthernet) { name = "ethernet" }
            else { name = "other" }
            network.withLock { $0 = name }
        }
        monitor.start(queue: DispatchQueue(label: "tw.captions.latency.network", qos: .utility))
    }

    func begin(info: [String: String]) {
        end()
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        var all = info
        all["network_at_start"] = network.withLock { $0 }
        let r = IosBridgeKt.createLatencyRecorder(startedAtMs: now, info: all)
        let url = dir.appendingPathComponent("\(now).csv")
        let header = Data(r.header.utf8)
        guard FileManager.default.createFile(atPath: url.path, contents: header),
              let h = try? FileHandle(forWritingTo: url) else {
            log.warning("latency log not started")
            return
        }
        _ = try? h.seekToEnd()
        recorder = r
        handle = h
        file = url
        written = 0
        bytes = header.count
        prune()
    }

    func record(_ event: TranscriptEvent) {
        guard let recorder, let handle else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard let line = IosBridgeKt.latencyLine(recorder: recorder, event: event, nowMs: now, network: network.withLock { $0 }) else { return }
        let data = Data((line + "\n").utf8)
        do {
            try handle.write(contentsOf: data)
            written += 1
            bytes += data.count
            if bytes > Self.maxFileBytes { end() }
        } catch {
            log.warning("latency log write failed")
            end()
        }
    }

    /// Captions cleared: the next text starts a new line.
    func newLine() { recorder?.startNewLine() }

    func end() {
        try? handle?.close()
        handle = nil
        recorder = nil
        // A session without any caption tells nothing.
        if written == 0, let file { try? FileManager.default.removeItem(at: file) }
        file = nil
        written = 0
    }

    private func files() -> [URL] {
        let all = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        return all.filter { $0.pathExtension == "csv" }
            .sorted { (Int64($0.deletingPathExtension().lastPathComponent) ?? 0) > (Int64($1.deletingPathExtension().lastPathComponent) ?? 0) }
    }

    /// Saved sessions, newest first (the one being written is included).
    func loadAll() -> [LatencyOverview] {
        try? handle?.synchronize()
        return files().compactMap { url in
            guard let text = try? String(contentsOf: url, encoding: .utf8) else { return nil }
            return IosBridgeKt.latencyOverview(text: text)
        }
    }

    /// All sessions in one file to send to the developer: the files one after another, oldest first.
    func exportAll() -> URL? {
        try? handle?.synchronize()
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd_HHmm"
        let out = FileManager.default.temporaryDirectory.appendingPathComponent("延遲紀錄_\(f.string(from: Date())).csv")
        var text = ""
        for url in files().reversed() {
            if let t = try? String(contentsOf: url, encoding: .utf8) { text += t + "\n" }
        }
        do {
            try text.write(to: out, atomically: true, encoding: .utf8)
            return out
        } catch {
            return nil
        }
    }

    func deleteAll() {
        for url in files() where url != file { try? FileManager.default.removeItem(at: url) }
    }

    private func prune() {
        for url in files().dropFirst(Self.maxSessions) { try? FileManager.default.removeItem(at: url) }
    }

    /// What this session ran on, for the top of its file.
    static func info(engine: String, speakers: Bool, tvMode: Bool) -> [String: String] {
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
        var system = utsname()
        uname(&system)
        let model = withUnsafeBytes(of: &system.machine) { raw in
            String(decoding: raw.prefix { $0 != 0 }, as: UTF8.self)
        }
        return [
            "engine": engine,
            "platform": "ios",
            "device": "Apple \(model)",
            "os": "\(UIDevice.current.systemName) \(UIDevice.current.systemVersion)",
            "app": version,
            "mic": "auto",
            "system_noise_suppression": "false",
            "speakers": String(speakers),
            "tv_mode": String(tvMode),
        ]
    }
}

/// 延遲紀錄 screen: how late captions were in each session, and sharing the logs for analysis.
struct LatencyView: View {
    @State private var sessions: [LatencyOverview] = []
    @State private var shared: URL?
    @State private var confirmDelete = false

    var body: some View {
        List {
            Section {
                HStack {
                    Button("分享紀錄檔") { shared = LatencyStore.shared.exportAll() }
                    Spacer()
                    Button("全部刪除", role: .destructive) { confirmDelete = true }
                }
                .buttonStyle(.borderless)
                .disabled(sessions.isEmpty)
            } footer: {
                Text("每次開始字幕，手機都會記下每段字幕比說話慢了幾秒，用來找出變慢的原因。只記時間、字數和網路種類，不記字幕內容和聲音，也不會自動上傳。")
            }
            if sessions.isEmpty {
                Text("還沒有紀錄。開始字幕並說幾句話後再回來看。").foregroundColor(.secondary)
            }
            ForEach(Array(sessions.enumerated()), id: \.offset) { _, s in
                VStack(alignment: .leading, spacing: 4) {
                    Text("\(Self.title(s))・\(Self.engineName(s.engine))・\(Self.minutes(s.durationSec))").font(.headline)
                    Text("開口到出字：一般 \(Self.sec(s.firstMedianSec))，較慢時 \(Self.sec(s.firstP90Sec))（共 \(s.lines) 句）")
                    Text((s.maxAtMs >= 0 ? "最慢 \(Self.sec(s.maxSec))（\(Self.clock(s.maxAtMs))）" : "最慢 —") + "，慢 3 秒以上 \(s.slowStretches) 次")
                        .foregroundColor(s.slowStretches > 0 ? .red : .secondary)
                    if let cause = s.cause { Text(cause).font(.footnote).foregroundColor(.secondary) }
                    if s.phoneOnly {
                        Text("離線只量得到手機來不及處理的時間，量不到模型本身多慢，不能直接和雲端比。").font(.footnote).foregroundColor(.secondary)
                    }
                    if !s.networks.isEmpty {
                        Text("網路：" + s.networks.map(Self.networkName).joined(separator: "、")).font(.footnote).foregroundColor(.secondary)
                    }
                }
                .padding(.vertical, 2)
            }
        }
        .navigationTitle("延遲紀錄")
        .onAppear { sessions = LatencyStore.shared.loadAll() }
        .sheet(item: Binding(get: { shared.map(SharedURL.init) }, set: { shared = $0?.url })) { item in
            LatencyShareSheet(items: [item.url])
        }
        .alert("刪除所有延遲紀錄？", isPresented: $confirmDelete) {
            Button("刪除", role: .destructive) {
                LatencyStore.shared.deleteAll()
                sessions = LatencyStore.shared.loadAll()
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("刪除後無法復原。正在進行中的這一次會保留。")
        }
    }

    private static func sec(_ x: Double) -> String { x < 0 ? "—" : String(format: "%.1f 秒", x) }

    private static func title(_ s: LatencyOverview) -> String {
        Transcript.dateFormat.string(from: Date(timeIntervalSince1970: Double(s.startedAtMs) / 1000))
    }

    private static func clock(_ ms: Int64) -> String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    private static func minutes(_ sec: Double) -> String { sec < 60 ? "\(Int(sec)) 秒" : "\(Int(sec / 60)) 分鐘" }

    private static func engineName(_ id: String) -> String {
        id == EngineInfo.azureId ? "Azure 雲端" : id == EngineInfo.dualId ? "雙軌" : (id.hasPrefix("sherpa") ? "離線" : id)
    }

    private static func networkName(_ n: String) -> String {
        switch n {
        case "wifi": return "Wi-Fi"
        case "cellular": return "行動網路"
        case "ethernet": return "有線網路"
        case "none": return "沒有網路"
        default: return "其他"
        }
    }
}

private struct SharedURL: Identifiable {
    let url: URL
    var id: URL { url }
}

private struct LatencyShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
