import Foundation

public enum TransportPathKind: String, Sendable, CaseIterable, Equatable {
    case bluetoothRfcomm = "Bluetooth RFCOMM"
    case wifiMtls = "Wi-Fi mTLS"
    case usbBridge = "USB Bridge"

    public var displayName: String { rawValue }
}

/// One candidate link. The closure returns the measured round-trip latency in
/// milliseconds on success, or `nil` when that path could not be established.
public struct TransportPathAttempt: Sendable {
    public let kind: TransportPathKind
    public let action: @Sendable () async -> Int?

    public init(kind: TransportPathKind, action: @escaping @Sendable () async -> Int?) {
        self.kind = kind
        self.action = action
    }
}

public struct TransportPathOutcome: Sendable, Equatable {
    public let kind: TransportPathKind
    public let latencyMs: Int

    public init(kind: TransportPathKind, latencyMs: Int) {
        self.kind = kind
        self.latencyMs = latencyMs
    }
}

/// Races every available transport path in parallel and keeps the first one that
/// actually establishes a usable link, cancelling the rest. Paths that lose the
/// race are abandoned rather than serialised, so a dead Wi-Fi subnet no longer
/// costs a Bluetooth link a 1.8s stall, and vice versa.
public actor TransportPathRacer {
    private enum RaceEvent: Sendable {
        case won(TransportPathOutcome)
        case timedOut
    }

    public init() {}

    public func race(
        _ attempts: [TransportPathAttempt],
        overallTimeout: TimeInterval = 8.0
    ) async -> TransportPathOutcome? {
        guard !attempts.isEmpty else { return nil }
        return await withTaskGroup(of: RaceEvent?.self) { group in
            for attempt in attempts {
                group.addTask {
                    guard let latency = await attempt.action() else { return nil }
                    return .won(TransportPathOutcome(kind: attempt.kind, latencyMs: latency))
                }
            }
            group.addTask {
                try? await Task.sleep(nanoseconds: UInt64(max(0.1, overallTimeout) * 1_000_000_000))
                return .timedOut
            }

            for await event in group {
                switch event {
                case .won(let outcome):
                    group.cancelAll()
                    return outcome
                case .timedOut:
                    group.cancelAll()
                    return nil
                case .none:
                    continue
                }
            }
            return nil
        }
    }
}
