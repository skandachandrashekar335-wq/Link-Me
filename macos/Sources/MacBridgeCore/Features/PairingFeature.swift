import CryptoKit
import Darwin
import Foundation
import Network

public struct PendingPairingApproval: Sendable, Equatable {
    public let peerDeviceId: String
    public let peerDeviceName: String
    public let peerCertSha256: String
    public let sasCode: String
    public let sharedBleSecret: Data
    public let bluetoothSessionKey: Data

    public init(
        peerDeviceId: String,
        peerDeviceName: String,
        peerCertSha256: String,
        sasCode: String,
        sharedBleSecret: Data,
        bluetoothSessionKey: Data = Data(repeating: 0, count: 32)
    ) {
        self.peerDeviceId = peerDeviceId
        self.peerDeviceName = peerDeviceName
        self.peerCertSha256 = peerCertSha256
        self.sasCode = sasCode
        self.sharedBleSecret = sharedBleSecret
        self.bluetoothSessionKey = bluetoothSessionKey.count == 32 ? bluetoothSessionKey : sharedBleSecret
    }
}

/// Feature 1: Encrypted QR Code Pairing & 6-digit SAS confirmation on macOS.
public actor PairingFeature {
    private let identityManager: IdentityManager
    private let trustStore: TrustStore
    private var activeSession: PairingCrypto?
    private var pendingApproval: PendingPairingApproval?
    private var listener: NWListener?
    public private(set) var activeListeningPort: UInt16 = 49152

    public init(identityManager: IdentityManager, trustStore: TrustStore) {
        self.identityManager = identityManager
        self.trustStore = trustStore
    }

    /// - Parameter bluetoothAddress: Already-resolved local BT MAC (`AA:BB:...`).
    ///   Callers pass a cached value; resolving IOBluetooth/`system_profiler` here
    ///   would block the pairing flow (and any concurrent work) for seconds.
    public func beginPairingSession(
        tcpPort: UInt16 = 49152,
        deviceName: String? = nil,
        bluetoothAddress: String? = nil
    ) throws -> (uri: PairingUriPayload, expiresAt: Date) {
        let identity = try identityManager.loadOrCreateIdentity()
        let session = PairingCrypto()
        self.activeSession = session
        self.pendingApproval = nil
        let effectivePort = activeListeningPort > 0 && tcpPort == 49152 ? activeListeningPort : tcpPort
        let uri = session.makePairingUri(
            deviceId: identity.deviceId,
            certSha256Hex: identity.certificateSha256Hex,
            tcpPort: effectivePort,
            bleServiceUuid: PairingUriPayload.defaultBleServiceUuid,
            lanHost: Self.localLanIPv4Address(),
            deviceName: deviceName ?? Host.current().localizedName,
            btAddress: bluetoothAddress
        )
        let expiresAt = session.createdAt.addingTimeInterval(PairingCrypto.sessionTtlSeconds)
        return (uri, expiresAt)
    }

    public func handleIncomingPairHello(_ hello: PairHelloPayload, now: Date = Date()) throws -> PendingPairingApproval {
        guard let session = activeSession else {
            throw PairingCryptoError.sessionExpired
        }
        let derived = try session.deriveSecrets(
            peerPublicKeyString: hello.ephemeralPublicKey,
            nonce: session.nonce,
            now: now
        )
        let approval = PendingPairingApproval(
            peerDeviceId: hello.deviceId,
            peerDeviceName: hello.deviceName,
            peerCertSha256: hello.spkiSha256,
            sasCode: derived.sasCode,
            sharedBleSecret: derived.sharedBleSecret,
            bluetoothSessionKey: derived.sessionKey
        )
        self.pendingApproval = approval
        return approval
    }

    public func handleIncomingPairCommit(
        _ commit: PairCommitPayload,
        now: Date = Date()
    ) throws -> (peer: TrustedPeer, ack: PairAckPayload) {
        guard let session = activeSession else {
            throw PairingCryptoError.sessionExpired
        }
        if let providedToken = commit.pairToken, !providedToken.isEmpty {
            let expectedData = Data(session.pairToken.lowercased().utf8)
            let providedData = Data(providedToken.lowercased().utf8)
            guard expectedData.count == providedData.count,
                  ConstantTime.equals(expectedData, providedData) else {
                throw PairingCryptoError.invalidPeerPublicKey
            }
        }
        let derived = try session.deriveSecrets(
            peerPublicKeyString: commit.ephemeralPublicKey,
            nonce: session.nonce,
            now: now
        )
        let expectedMacHex = PairingCommitMac.computeHex(
            sharedBleSecret: derived.sharedBleSecret,
            deviceId: commit.deviceId,
            spkiSha256: commit.spkiSha256,
            ephemeralPublicKey: commit.ephemeralPublicKey
        )
        guard let expectedData = Data(hexString: expectedMacHex),
              let providedData = Data(hexString: commit.sasMacHex),
              ConstantTime.equals(expectedData, providedData) else {
            throw PairingCryptoError.invalidPeerPublicKey
        }

        let peer = TrustedPeer(
            deviceId: commit.deviceId,
            deviceName: commit.deviceName,
            pinnedCertSha256: commit.spkiSha256,
            sharedBleSecret: derived.sharedBleSecret,
            bluetoothSessionKey: derived.sessionKey
        )
        try trustStore.savePeer(peer)
        activeSession = nil
        pendingApproval = nil

        let identity = try identityManager.loadOrCreateIdentity()
        let battery = MacBatteryMonitor.readBattery()
        let ack = PairAckPayload(
            deviceId: identity.deviceId,
            deviceName: Host.current().localizedName ?? "MacBridge",
            platform: "macos",
            spkiSha256: identity.certificateSha256Hex,
            accepted: true,
            batteryLevel: battery.level ?? 0,
            isCharging: battery.isCharging
        )
        return (peer, ack)
    }

    /// Keeps one live pairing session available so a phone that opens the Bluetooth link can
    /// negotiate a fresh SAS without any QR hand-off. Expired sessions are replaced.
    @discardableResult
    public func ensureFreshSession(now: Date = Date()) -> Bool {
        if let session = activeSession, !session.isExpired(at: now) {
            return true
        }
        activeSession = PairingCrypto()
        pendingApproval = nil
        return true
    }

    public func hasActivePairingWindow(at date: Date = Date()) -> Bool {
        guard let session = activeSession else { return false }
        return !session.isExpired(at: date)
    }

    public func buildMacPairHello(deviceName: String? = nil) throws -> PairHelloPayload {
        guard let session = activeSession else {
            throw PairingCryptoError.sessionExpired
        }
        let identity = try identityManager.loadOrCreateIdentity()
        let battery = MacBatteryMonitor.readBattery()
        return PairHelloPayload(
            deviceId: identity.deviceId,
            deviceName: deviceName ?? (Host.current().localizedName ?? "MacBridge"),
            platform: "macos",
            ephemeralPublicKey: session.publicKeyBase64Url,
            spkiSha256: identity.certificateSha256Hex,
            protocolVersion: 3,
            pairToken: session.pairToken,
            nonce: session.nonce.hexString,
            batteryLevel: battery.level ?? 100,
            isCharging: battery.isCharging
        )
    }

    public func buildPairAck(deviceName: String? = nil) throws -> PairAckPayload {
        let identity = try identityManager.loadOrCreateIdentity()
        let battery = MacBatteryMonitor.readBattery()
        return PairAckPayload(
            deviceId: identity.deviceId,
            deviceName: deviceName ?? (Host.current().localizedName ?? "MacBridge"),
            platform: "macos",
            spkiSha256: identity.certificateSha256Hex,
            accepted: true,
            batteryLevel: battery.level ?? 0,
            isCharging: battery.isCharging
        )
    }

    public func confirmAndTrust() throws -> TrustedPeer {
        guard let approval = pendingApproval else {
            throw PairingCryptoError.sessionExpired
        }
        let peer = TrustedPeer(
            deviceId: approval.peerDeviceId,
            deviceName: approval.peerDeviceName,
            pinnedCertSha256: approval.peerCertSha256,
            sharedBleSecret: approval.sharedBleSecret,
            bluetoothSessionKey: approval.bluetoothSessionKey
        )
        try trustStore.savePeer(peer)
        activeSession = nil
        pendingApproval = nil
        return peer
    }

    public func rejectPairing() {
        activeSession = nil
        pendingApproval = nil
        listener?.cancel()
        listener = nil
    }

    public func ensureTemporaryListener(
        parameters: NWParameters = .tcp,
        onReadyPort: @escaping @Sendable (UInt16) -> Void,
        onPairHelloReceived: (@Sendable (PairHelloPayload) -> Void)? = nil,
        onPairCommitReceived: (@Sendable (PairCommitPayload) async -> PairAckPayload?)? = nil
    ) async throws -> UInt16 {
        if listener != nil, activeListeningPort > 0 {
            onReadyPort(activeListeningPort)
            return activeListeningPort
        }
        final class OnceBox: @unchecked Sendable {
            private let lock = NSLock()
            private var done = false
            private let continuation: CheckedContinuation<UInt16, Error>
            init(_ continuation: CheckedContinuation<UInt16, Error>) { self.continuation = continuation }
            func resume(_ result: Result<UInt16, Error>) {
                let shouldResume = lock.withLock { () -> Bool in
                    guard !done else { return false }
                    done = true
                    return true
                }
                if shouldResume {
                    continuation.resume(with: result)
                }
            }
        }
        return try await withCheckedThrowingContinuation { continuation in
            let box = OnceBox(continuation)
            do {
                try startTemporaryListener(
                    parameters: parameters,
                    onReadyPort: { port in
                        onReadyPort(port)
                        box.resume(.success(port))
                    },
                    onPairHelloReceived: onPairHelloReceived,
                    onPairCommitReceived: onPairCommitReceived
                )
            } catch {
                box.resume(.failure(error))
            }
        }
    }

    public func startTemporaryListener(
        parameters: NWParameters = .tcp,
        onReadyPort: @escaping @Sendable (UInt16) -> Void,
        onPairHelloReceived: (@Sendable (PairHelloPayload) -> Void)? = nil,
        onPairCommitReceived: (@Sendable (PairCommitPayload) async -> PairAckPayload?)? = nil
    ) throws {
        listener?.cancel()
        let newListener = try NWListener(using: parameters)
        newListener.service = NWListener.Service(name: "LinkMe-Pair", type: "_linkme-pair._tcp", domain: "local.")
        newListener.stateUpdateHandler = { [weak self] state in
            if case .ready = state, let port = newListener.port?.rawValue {
                Task { await self?.setActivePort(port) }
                onReadyPort(port)
            }
        }
        newListener.newConnectionHandler = { connection in
            connection.start(queue: DispatchQueue(label: "com.linkme.macbridge.pairing-conn"))
            Self.readPairingFrames(
                from: connection,
                onPairHelloReceived: onPairHelloReceived,
                onPairCommitReceived: onPairCommitReceived
            )
        }
        newListener.start(queue: DispatchQueue(label: "com.linkme.macbridge.pairing-listener"))
        self.listener = newListener
    }

    private func setActivePort(_ port: UInt16) {
        self.activeListeningPort = port
    }

    private static func readPairingFrames(
        from connection: NWConnection,
        onPairHelloReceived: (@Sendable (PairHelloPayload) -> Void)?,
        onPairCommitReceived: (@Sendable (PairCommitPayload) async -> PairAckPayload?)?
    ) {
        connection.receive(minimumIncompleteLength: 16, maximumLength: 65_536) { data, _, isComplete, error in
            guard let data, error == nil else {
                connection.cancel()
                return
            }
            if let frame = try? WireFrame.decode(from: data) {
                switch frame.messageType {
                case .pairHello:
                    if let hello = try? JSONDecoder().decode(PairHelloPayload.self, from: frame.payload) {
                        onPairHelloReceived?(hello)
                    }
                    if !isComplete {
                        Self.readPairingFrames(
                            from: connection,
                            onPairHelloReceived: onPairHelloReceived,
                            onPairCommitReceived: onPairCommitReceived
                        )
                    } else {
                        connection.cancel()
                    }
                case .pairCommit:
                    if let commit = try? JSONDecoder().decode(PairCommitPayload.self, from: frame.payload) {
                        Task {
                            if let ack = await onPairCommitReceived?(commit),
                               let ackData = try? JSONEncoder().encode(ack),
                               let ackFrame = try? WireFrame(messageType: .pairAck, sequenceId: frame.sequenceId &+ 1, payload: ackData) {
                                connection.send(content: FrameEncoder.encode(ackFrame), completion: .contentProcessed { _ in
                                    connection.cancel()
                                })
                            } else {
                                connection.cancel()
                            }
                        }
                    } else {
                        connection.cancel()
                    }
                default:
                    connection.cancel()
                }
            } else {
                connection.cancel()
            }
        }
    }

    public static func localLanIPv4Address() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        for ptr in sequence(first: firstAddr, next: { $0.pointee.ifa_next }) {
            let interface = ptr.pointee
            let flags = Int32(interface.ifa_flags)
            guard (flags & IFF_UP) != 0, (flags & IFF_LOOPBACK) == 0 else { continue }
            let addrFamily = interface.ifa_addr.pointee.sa_family
            guard addrFamily == UInt8(AF_INET) else { continue }
            let name = String(cString: interface.ifa_name)
            guard !name.hasPrefix("utun"), !name.hasPrefix("awdl"),
                  !name.hasPrefix("llw"), !name.hasPrefix("bridge"),
                  name.hasPrefix("en") else { continue }
            var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(
                interface.ifa_addr,
                socklen_t(interface.ifa_addr.pointee.sa_len),
                &hostname,
                socklen_t(hostname.count),
                nil,
                0,
                NI_NUMERICHOST
            ) == 0 {
                let ip = String(cString: hostname)
                if !ip.hasPrefix("127.") && !ip.hasPrefix("169.254.") {
                    return ip
                }
            }
        }
        return nil
    }
}
