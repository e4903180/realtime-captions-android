// captions-audio-tap: writes what the Mac is playing to stdout, for the 即時字幕 desktop app (ADR-043).
//
// Uses a Core Audio process tap (macOS 14.2+) on all processes, attached to a private aggregate
// device built on the default output. macOS asks once for permission to record system audio
// (NSAudioCaptureUsageDescription in the app's Info.plist). Nothing is saved.
//
// Output: a 4-byte little-endian Int32 sample rate, then mono Float32 little-endian samples.
// Exits when stdin closes (the app stopped or quit), removing the tap and the device.

import AudioToolbox
import CoreAudio
import Foundation

setvbuf(stdout, nil, _IONBF, 0)

func fail(_ message: String, _ status: OSStatus = 0) -> Never {
    FileHandle.standardError.write("captions-audio-tap: \(message) (\(status))\n".data(using: .utf8)!)
    exit(1)
}

func getProperty<T>(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector, _ value: inout T) -> OSStatus {
    var address = AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
    var size = UInt32(MemoryLayout<T>.size)
    return AudioObjectGetPropertyData(object, &address, 0, nil, &size, &value)
}

guard #available(macOS 14.2, *) else { fail("需要 macOS 14.2 以上") }

// 0. Permission to record system audio. Without it the tap silently delivers zeros, so ask first
// (TCC is a private framework, but its preflight/request calls are the only way to know; the same
// approach as Apple's own sample-code era tools). Results: 0 granted, 1 denied, 2 not asked yet.
typealias PreflightFn = @convention(c) (CFString, CFDictionary?) -> Int
typealias RequestFn = @convention(c) (CFString, CFDictionary?, @escaping @convention(block) (Bool) -> Void) -> Void
if let tcc = dlopen("/System/Library/PrivateFrameworks/TCC.framework/Versions/A/TCC", RTLD_NOW),
   let preflightSym = dlsym(tcc, "TCCAccessPreflight") {
    let service = "kTCCServiceAudioCapture" as CFString
    let state = unsafeBitCast(preflightSym, to: PreflightFn.self)(service, nil)
    if state == 1 { fail("NO_PERMISSION") }
    if state != 0, let requestSym = dlsym(tcc, "TCCAccessRequest") {
        let done = DispatchSemaphore(value: 0)
        var granted = false
        unsafeBitCast(requestSym, to: RequestFn.self)(service, nil) { ok in
            granted = ok
            done.signal()
        }
        if done.wait(timeout: .now() + 120) == .timedOut || !granted { fail("NO_PERMISSION") }
    }
}

// 1. A tap on everything the Mac plays (no process excluded), not muting it.
let tapDescription = CATapDescription(stereoGlobalTapButExcludeProcesses: [])
tapDescription.uuid = UUID()
tapDescription.isPrivate = true
tapDescription.muteBehavior = .unmuted
tapDescription.name = "Captions system audio"
var tapID = AudioObjectID(kAudioObjectUnknown)
var status = AudioHardwareCreateProcessTap(tapDescription, &tapID)
if status != noErr { fail("無法建立系統聲音擷取", status) }

var format = AudioStreamBasicDescription()
status = getProperty(tapID, kAudioTapPropertyFormat, &format)
if status != noErr { fail("無法讀取聲音格式", status) }

// 2. A private aggregate device on the default output that carries the tap.
var outputDevice = AudioObjectID(kAudioObjectUnknown)
status = getProperty(AudioObjectID(kAudioObjectSystemObject), kAudioHardwarePropertyDefaultSystemOutputDevice, &outputDevice)
if status != noErr { fail("找不到播放裝置", status) }
var outputUIDRef: Unmanaged<CFString>?
status = getProperty(outputDevice, kAudioDevicePropertyDeviceUID, &outputUIDRef)
guard status == noErr, let outputUID = outputUIDRef?.takeRetainedValue() else { fail("無法讀取播放裝置", status) }

let aggregate: [String: Any] = [
    kAudioAggregateDeviceNameKey: "Captions tap",
    kAudioAggregateDeviceUIDKey: UUID().uuidString,
    kAudioAggregateDeviceMainSubDeviceKey: outputUID as String,
    kAudioAggregateDeviceIsPrivateKey: true,
    kAudioAggregateDeviceIsStackedKey: false,
    kAudioAggregateDeviceTapAutoStartKey: true,
    kAudioAggregateDeviceSubDeviceListKey: [[kAudioSubDeviceUIDKey: outputUID as String]],
    kAudioAggregateDeviceTapListKey: [[kAudioSubTapDriftCompensationKey: true, kAudioSubTapUIDKey: tapDescription.uuid.uuidString]],
]
var deviceID = AudioObjectID(kAudioObjectUnknown)
status = AudioHardwareCreateAggregateDevice(aggregate as CFDictionary, &deviceID)
if status != noErr { fail("無法建立擷取裝置", status) }

func cleanUp() {
    AudioHardwareDestroyAggregateDevice(deviceID)
    AudioHardwareDestroyProcessTap(tapID)
}

// 3. Header, then mono float samples from the IO callback.
var rate = Int32(format.mSampleRate).littleEndian
_ = withUnsafeBytes(of: &rate) { write(1, $0.baseAddress, 4) }

let channels = Int(max(1, format.mChannelsPerFrame))
let nonInterleaved = format.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0
var mono = [Float](repeating: 0, count: 8192)

var procID: AudioDeviceIOProcID?
status = AudioDeviceCreateIOProcIDWithBlock(&procID, deviceID, nil) { _, input, _, _, _ in
    let buffers = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: input))
    guard buffers.count > 0, let first = buffers[0].mData else { return }
    let frames: Int
    if nonInterleaved {
        frames = Int(buffers[0].mDataByteSize) / MemoryLayout<Float>.size
    } else {
        frames = Int(buffers[0].mDataByteSize) / MemoryLayout<Float>.size / channels
    }
    if frames == 0 { return }
    if mono.count < frames { mono = [Float](repeating: 0, count: frames) }
    if nonInterleaved {
        let n = buffers.count
        for f in 0..<frames {
            var s: Float = 0
            for b in 0..<n { s += buffers[b].mData!.assumingMemoryBound(to: Float.self)[f] }
            mono[f] = s / Float(n)
        }
    } else {
        let p = first.assumingMemoryBound(to: Float.self)
        for f in 0..<frames {
            var s: Float = 0
            for c in 0..<channels { s += p[f * channels + c] }
            mono[f] = s / Float(channels)
        }
    }
    mono.withUnsafeBytes { raw in
        var offset = 0
        let total = frames * MemoryLayout<Float>.size
        while offset < total {
            let n = write(1, raw.baseAddress! + offset, total - offset)
            if n <= 0 { cleanUp(); exit(0) } // the app went away
            offset += n
        }
    }
}
if status != noErr { fail("無法開始擷取", status) }
status = AudioDeviceStart(deviceID, procID)
if status != noErr { fail("無法開始擷取", status) }

signal(SIGPIPE, SIG_IGN)
for sig in [SIGTERM, SIGINT] {
    signal(sig) { _ in
        AudioHardwareDestroyAggregateDevice(deviceID)
        AudioHardwareDestroyProcessTap(tapID)
        exit(0)
    }
}

// 4. Run until the app closes our stdin.
DispatchQueue.global().async {
    while let _ = readLine(strippingNewline: true) {}
    AudioDeviceStop(deviceID, procID)
    if let procID { AudioDeviceDestroyIOProcID(deviceID, procID) }
    cleanUp()
    exit(0)
}
dispatchMain()
