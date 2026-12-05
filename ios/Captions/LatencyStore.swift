import CaptionsCore
import Charts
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

    /// Logs a caption update; returns its sample (nil without timing) for the live numbers (ADR-049).
    @discardableResult
    func record(_ event: TranscriptEvent) -> LatencySample? {
        guard let recorder else { return nil }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard let sample = IosBridgeKt.latencySample(recorder: recorder, event: event, nowMs: now, network: network.withLock { $0 }) else { return nil }
        guard let handle else { return sample }
        let data = Data((IosBridgeKt.latencyCsvLine(sample: sample) + "\n").utf8)
        do {
            try handle.write(contentsOf: data)
            written += 1
            bytes += data.count
            if bytes > Self.maxFileBytes { end() }
        } catch {
            log.warning("latency log write failed")
            end()
        }
        return sample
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

/// 延遲分析與紀錄 (ADR-046, ADR-049): the analysis of saved sessions on the phone itself (shared
/// core LatencyAnalysis), then each session with a chart of its delay. Sharing stays an option.
struct LatencyView: View {
    @State private var sessions: [LatencyOverview] = []
    @State private var shared: URL?
    @State private var confirmDelete = false
    @State private var tab = 0
    @State private var days = 7

    var body: some View {
        List {
            Section {
                Picker("", selection: $tab) {
                    Text("分析").tag(0)
                    Text("每次紀錄").tag(1)
                }
                .pickerStyle(.segmented)
            }
            if sessions.isEmpty {
                Text("還沒有紀錄。開始字幕並說幾句話後再回來看。").foregroundColor(.secondary)
            } else if tab == 0 {
                analysis
            } else {
                records
            }
        }
        .navigationTitle("延遲分析")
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

    @ViewBuilder private var analysis: some View {
        let since: Int64 = days == 0 ? 0 : Int64(Date().addingTimeInterval(-Double(days) * 86_400).timeIntervalSince1970 * 1000)
        let r = IosBridgeKt.latencyAnalyze(overviews: sessions, sinceMs: since)
        Section {
            Picker("範圍", selection: $days) {
                Text("最近 7 天").tag(7)
                Text("最近 30 天").tag(30)
                Text("全部").tag(0)
            }
            .pickerStyle(.segmented)
        }
        if r.lines == 0 {
            Text("這段時間沒有紀錄。").foregroundColor(.secondary)
        } else {
            Section {
                ForEach(Array(r.findings.enumerated()), id: \.offset) { _, f in Text(f) }
            } header: {
                Text("結論")
            } footer: {
                Text("「出字延遲」是每句從開口到第一個字出現的時間；「一般」是中位數，「九成」是 90% 的句子在這之內。")
            }
            Section("依引擎") {
                ForEach(Array(r.byEngine.enumerated()), id: \.offset) { _, g in groupRow(g) }
            }
            Section("出字延遲分佈（\(r.lines) 句）") {
                let most = max(0.01, r.histogram.map(\.share).max() ?? 0)
                ForEach(Array(r.histogram.enumerated()), id: \.offset) { _, b in
                    HStack {
                        Text(b.label).font(.footnote).frame(width: 92, alignment: .leading)
                        GeometryReader { g in
                            RoundedRectangle(cornerRadius: 3)
                                .fill(b.fromSec >= 3 ? Color.red : Color.green)
                                .frame(width: g.size.width * CGFloat(b.share / most))
                        }
                        .frame(height: 16)
                        Text("\(b.lines)（\(Int((b.share * 100).rounded()))%）").font(.footnote).foregroundColor(.secondary).frame(width: 80, alignment: .trailing)
                    }
                }
            }
            if !r.byNetwork.isEmpty {
                Section("雲端依網路") {
                    ForEach(Array(r.byNetwork.enumerated()), id: \.offset) { _, g in groupRow(g) }
                }
            }
            Section("最慢的時刻") {
                if r.slowMoments.isEmpty { Text("沒有慢到 3 秒以上的時候。").foregroundColor(.secondary) }
                ForEach(Array(r.slowMoments.prefix(10).enumerated()), id: \.offset) { _, m in
                    VStack(alignment: .leading, spacing: 2) {
                        Text("\(Self.dayClock(m.atMs))・\(IosBridgeKt.latencyEngineName(id: m.engine))・最慢 \(Self.sec(m.worstSec))")
                        Text(Self.where_(m)).font(.footnote).foregroundColor(.secondary)
                    }
                }
                if r.slowMoments.count > 10 { Text("…另外 \(r.slowMoments.count - 10) 次").font(.footnote).foregroundColor(.secondary) }
            }
        }
    }

    @ViewBuilder private var records: some View {
        Section {
            HStack {
                Button("分享紀錄檔") { shared = LatencyStore.shared.exportAll() }
                Spacer()
                Button("全部刪除", role: .destructive) { confirmDelete = true }
            }
            .buttonStyle(.borderless)
        } footer: {
            Text("每次開始字幕，手機都會記下每段字幕比說話慢了幾秒。只記時間、字數和網路種類，不記字幕內容和聲音，也不會自動上傳。點一次紀錄看延遲的變化。")
        }
        ForEach(Array(sessions.enumerated()), id: \.offset) { _, s in
            NavigationLink { LatencySessionView(session: s) } label: { summary(s) }
        }
    }

    private func groupRow(_ g: LatencyGroup) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text("\(g.name)（\(g.sessions) 次、\(g.lines) 句）").font(.headline)
            Text("一般 \(Self.sec(IosBridgeKt.secOrNone(x: g.medianSec)))・九成 \(Self.sec(IosBridgeKt.secOrNone(x: g.p90Sec)))・最慢 \(Self.sec(IosBridgeKt.secOrNone(x: g.maxSec)))・慢 3 秒以上 \(Int((g.slowShare * 100).rounded()))%")
                .font(.subheadline)
        }
    }

    private func summary(_ s: LatencyOverview) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("\(Self.title(s))・\(IosBridgeKt.latencyEngineName(id: s.engine))・\(Self.minutes(s.durationSec))").font(.headline)
            Text("開口到出字：一般 \(Self.sec(s.firstMedianSec))，較慢時 \(Self.sec(s.firstP90Sec))（共 \(s.lines) 句）")
            Text((s.maxAtMs >= 0 ? "最慢 \(Self.sec(s.maxSec))（\(Self.clock(s.maxAtMs))）" : "最慢 —") + "，慢 3 秒以上 \(s.slowStretches) 次")
                .foregroundColor(s.slowStretches > 0 ? .red : .secondary)
            if let cause = s.cause { Text(cause).font(.footnote).foregroundColor(.secondary) }
            if s.phoneOnly {
                Text("離線只量得到手機來不及處理的時間，量不到模型本身多慢，不能直接和雲端比。").font(.footnote).foregroundColor(.secondary)
            }
            if !s.networks.isEmpty {
                Text("網路：" + s.networks.map { IosBridgeKt.latencyNetworkName(name: $0) }.joined(separator: "、")).font(.footnote).foregroundColor(.secondary)
            }
        }
        .padding(.vertical, 2)
    }

    static func where_(_ m: SlowMoment) -> String {
        var t = "\(m.place)（手機 \(sec(m.phoneSec))"
        if let after = m.afterSentSec { t += "、送出後 \(sec(after.doubleValue))" }
        t += "）・\(IosBridgeKt.latencyNetworkName(name: m.network))"
        if m.lastedSec >= 1 { t += "・持續 \(sec(m.lastedSec))" }
        return t
    }

    static func sec(_ x: Double) -> String { x < 0 ? "—" : String(format: "%.1f 秒", x) }

    static func title(_ s: LatencyOverview) -> String {
        Transcript.dateFormat.string(from: Date(timeIntervalSince1970: Double(s.startedAtMs) / 1000))
    }

    static func clock(_ ms: Int64) -> String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    static func dayClock(_ ms: Int64) -> String {
        let f = DateFormatter()
        f.dateFormat = "M/d HH:mm:ss"
        return f.string(from: Date(timeIntervalSince1970: Double(ms) / 1000))
    }

    static func minutes(_ sec: Double) -> String { sec < 60 ? "\(Int(sec)) 秒" : "\(Int(sec / 60)) 分鐘" }
}

/// One session: its delay over time (blue: total; orange: waiting on the phone; red: 3 s) and slow moments.
struct LatencySessionView: View {
    let session: LatencyOverview

    var body: some View {
        let points = IosBridgeKt.latencyTimeline(overview: session)
        let moments = IosBridgeKt.latencySlowMoments(overview: session)
        List {
            Section {
                Chart {
                    ForEach(Array(points.enumerated()), id: \.offset) { _, p in
                        AreaMark(x: .value("秒", p.elapsedSec), y: .value("手機", p.backlogSec))
                            .foregroundStyle(Color.orange.opacity(0.5))
                        LineMark(x: .value("秒", p.elapsedSec), y: .value("延遲", p.lagSec))
                            .foregroundStyle(Color.blue)
                    }
                    RuleMark(y: .value("慢", 3.0))
                        .foregroundStyle(Color.red)
                        .lineStyle(StrokeStyle(lineWidth: 1, dash: [4, 4]))
                }
                .chartXAxisLabel("開始後秒數")
                .chartYAxisLabel("延遲（秒）")
                .frame(height: 200)
            } footer: {
                Text("藍線：延遲；橘色：卡在手機的部分；紅虛線：3 秒。")
            }
            Section("慢 3 秒以上") {
                if moments.isEmpty { Text("沒有。").foregroundColor(.secondary) }
                ForEach(Array(moments.enumerated()), id: \.offset) { _, m in
                    VStack(alignment: .leading, spacing: 2) {
                        Text("\(LatencyView.clock(m.atMs)) 最慢 \(LatencyView.sec(m.worstSec))")
                        Text(LatencyView.where_(m)).font(.footnote).foregroundColor(.secondary)
                    }
                }
            }
        }
        .navigationTitle(LatencyView.title(session))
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
