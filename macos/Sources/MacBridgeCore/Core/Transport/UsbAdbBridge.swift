import Foundation

/// USB-attached Android devices are reachable from this Mac through an ADB
/// reverse tunnel (`adb reverse tcp:<port> tcp:<port>`), which turns the phone's
/// `127.0.0.1:<port>` into this Mac's listener port. That makes USB a first-class
/// zero-configuration transport path for development and for LAN-restricted networks.
public struct AdbDevice: Sendable, Equatable {
    public let serial: String
    public let state: String

    public init(serial: String, state: String) {
        self.serial = serial
        self.state = state
    }

    public var isUsable: Bool {
        state == "device"
    }
}

public enum UsbAdbBridge {
    public static let candidatePaths: [String] = [
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
        "/opt/homebrew/share/android-commandlinetools/platform-tools/adb",
        "/usr/local/share/android-commandlinetools/platform-tools/adb",
        "\(NSHomeDirectory())/Library/Android/sdk/platform-tools/adb"
    ]

    public static func adbExecutablePath() -> String? {
        candidatePaths.first { FileManager.default.isExecutableFile(atPath: $0) }
    }

    /// Parses `adb devices` into serial/state pairs.
    public static func listDevices() -> [AdbDevice] {
        guard let adb = adbExecutablePath(),
              let result = run(adb, ["devices"]),
              result.status == 0 else {
            return []
        }
        return result.output.split(separator: "\n").compactMap { rawLine -> AdbDevice? in
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            guard !line.isEmpty,
                  !line.hasPrefix("List of devices"),
                  !line.hasPrefix("*") else {
                return nil
            }
            let fields = line.split(whereSeparator: { $0 == " " || $0 == "\t" })
            guard fields.count >= 2 else { return nil }
            return AdbDevice(serial: String(fields[0]), state: String(fields[1]))
        }
    }

    public static func isReady() -> Bool {
        listDevices().contains { $0.isUsable }
    }

    /// Installs `adb reverse tcp:<port> tcp:<port>` on every attached device.
    @discardableResult
    public static func ensureReverse(port: UInt16) -> Int {
        guard port > 0, let adb = adbExecutablePath() else { return 0 }
        var configured = 0
        for device in listDevices() where device.isUsable {
            if let result = run(adb, ["-s", device.serial, "reverse", "tcp:\(port)", "tcp:\(port)"]),
               result.status == 0 {
                configured += 1
            }
        }
        return configured
    }

    private static func run(_ executable: String, _ arguments: [String]) -> (status: Int32, output: String)? {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = arguments
        let stdout = Pipe()
        let stderr = Pipe()
        process.standardOutput = stdout
        process.standardError = stderr
        do {
            try process.run()
        } catch {
            return nil
        }
        let watchdog = DispatchWorkItem {
            if process.isRunning { process.terminate() }
        }
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 6, execute: watchdog)
        let data = stdout.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        watchdog.cancel()
        return (process.terminationStatus, String(data: data, encoding: .utf8) ?? "")
    }
}
