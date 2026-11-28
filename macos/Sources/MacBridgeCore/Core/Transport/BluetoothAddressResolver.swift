import Foundation
@preconcurrency import IOBluetooth

/// Resolves the host Mac's Bluetooth controller MAC address in canonical
/// `AA:BB:CC:DD:EE:FF` form.
///
/// On Apple Silicon Macs `IOBluetoothHostController.default()?.addressAsString()`
/// returns hyphenated lowercase strings (`"aa-bb-cc-dd-ee-ff"`), an empty string,
/// `nil`, or the all-zero placeholder `"00-00-00-00-00-00"`. When that happens we
/// fall back to parsing `system_profiler SPBluetoothDataType`, and cache whichever
/// address validated first so repeated QR renders stay stable.
public final class BluetoothAddressResolver: @unchecked Sendable {
    public static let shared = BluetoothAddressResolver()

    private let lock = NSLock()
    private var cachedAddress: String?
    private var didAttemptResolution = false

    public init() {}

    /// Returns a validated, uppercased, colon-separated address or `nil`.
    public func resolveLocalBluetoothMacAddress() -> String? {
        lock.lock()
        defer { lock.unlock() }
        if didAttemptResolution {
            return cachedAddress
        }
        didAttemptResolution = true

        if let raw = Self.controllerAddress(timeout: 2.0),
           let normalized = Self.normalize(raw) {
            cachedAddress = normalized
            return normalized
        }

        if let raw = Self.readSystemProfilerBluetoothAddress(),
           let normalized = Self.normalize(raw) {
            cachedAddress = normalized
            return normalized
        }

        cachedAddress = nil
        return nil
    }

    /// Non-blocking accessor: returns only an already-resolved address, so callers
    /// on the main thread (QR render, UI refresh) never wait on IOBluetooth or
    /// `system_profiler`.
    public func cachedAddressOnly() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return cachedAddress
    }

    /// Test hook: clears the memoized result.
    public func resetCache() {
        lock.lock()
        defer { lock.unlock() }
        didAttemptResolution = false
        cachedAddress = nil
    }

    /// Normalizes `aa-bb-cc-dd-ee-ff` / `AA:BB:CC:DD:EE:FF` / `aabbccddeeff`
    /// into `AA:BB:CC:DD:EE:FF`, rejecting malformed and all-zero values.
    public static func normalize(_ raw: String?) -> String? {
        guard var candidate = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
              !candidate.isEmpty else {
            return nil
        }
        candidate = candidate
            .replacingOccurrences(of: "-", with: ":")
            .replacingOccurrences(of: " ", with: "")
            .uppercased()

        if !candidate.contains(":"), candidate.count == 12, candidate.allSatisfy({ Self.hexDigits.contains($0) }) {
            var grouped: [String] = []
            var index = candidate.startIndex
            while index < candidate.endIndex {
                let next = candidate.index(index, offsetBy: 2)
                grouped.append(String(candidate[index..<next]))
                index = next
            }
            candidate = grouped.joined(separator: ":")
        }

        guard isValid(candidate) else { return nil }
        guard candidate != "00:00:00:00:00:00" else { return nil }
        return candidate
    }

    public static func isValid(_ address: String) -> Bool {
        let parts = address.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 6 else { return false }
        for part in parts where part.count != 2 {
            return false
        }
        return parts.allSatisfy { part in part.allSatisfy { Self.hexDigits.contains($0) } }
    }

    private static let hexDigits = Set("0123456789ABCDEFabcdef")

    /// Bounded read of the controller address: on first use macOS may show the
    /// Bluetooth TCC prompt, and blocking QR generation on that is not acceptable.
    private static func controllerAddress(timeout: TimeInterval) -> String? {
        final class Box: @unchecked Sendable {
            var value: String?
        }
        let box = Box()
        let semaphore = DispatchSemaphore(value: 0)
        DispatchQueue.global(qos: .userInitiated).async {
            box.value = IOBluetoothHostController.default()?.addressAsString()
            semaphore.signal()
        }
        guard semaphore.wait(timeout: .now() + timeout) == .success else { return nil }
        return box.value
    }

    /// Parses the first `Address: XX:XX:XX:XX:XX:XX` line out of
    /// `system_profiler SPBluetoothDataType`.
    public static func readSystemProfilerBluetoothAddress(timeout: TimeInterval = 8) -> String? {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/sbin/system_profiler")
        process.arguments = ["SPBluetoothDataType", "-detailLevel", "mini"]
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = FileHandle.nullDevice

        do {
            try process.run()
        } catch {
            return nil
        }

        let watchdog = DispatchWorkItem {
            if process.isRunning { process.terminate() }
        }
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + timeout, execute: watchdog)

        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        watchdog.cancel()

        guard let output = String(data: data, encoding: .utf8) else { return nil }
        for line in output.split(separator: "\n") {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            guard let range = trimmed.range(of: "Address:", options: [.caseInsensitive]) else { continue }
            let value = trimmed[range.upperBound...]
                .trimmingCharacters(in: .whitespaces)
            if normalize(value) != nil {
                return value
            }
        }
        return nil
    }
}

