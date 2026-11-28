import Foundation
@preconcurrency import IOBluetooth

/// Diagnostic snapshot of the macOS RFCOMM link, surfaced in the Studio UI.
public struct RfcommDiagnostics: Sendable, Equatable {
    public var localAddress: String?
    public var listeningChannel: UInt8?
    public var isListening: Bool
    public var isConnected: Bool
    public var lastError: String?
    public var serviceName: String

    public init(
        localAddress: String? = nil,
        listeningChannel: UInt8? = nil,
        isListening: Bool = false,
        isConnected: Bool = false,
        lastError: String? = nil,
        serviceName: String = MacBtRfcommTransport.serviceName
    ) {
        self.localAddress = localAddress
        self.listeningChannel = listeningChannel
        self.isListening = isListening
        self.isConnected = isConnected
        self.lastError = lastError
        self.serviceName = serviceName
    }

    public var listeningLabel: String {
        guard let listeningChannel else { return isListening ? "Listening" : "Off" }
        return "Listening Ch \(listeningChannel)"
    }
}

/// Lock-protected mutable state. IOBluetooth callbacks arrive on the main run
/// loop while sends can originate from any actor, so all access goes through it.
private final class RfcommState: @unchecked Sendable {
    private let lock = NSLock()
    private var _channel: IOBluetoothRFCOMMChannel?
    private var _connected = false
    private var _sdpRecord: IOBluetoothSDPServiceRecord?
    private var _notification: IOBluetoothUserNotification?
    private var _listeningChannel: BluetoothRFCOMMChannelID?
    private var _lastError: String?
    private var _decoder = FrameDecoder()

    func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    var channel: IOBluetoothRFCOMMChannel? {
        get { withLock { _channel } }
        set { withLock { _channel = newValue } }
    }

    var connected: Bool {
        get { withLock { _connected } }
        set { withLock { _connected = newValue } }
    }

    var sdpRecord: IOBluetoothSDPServiceRecord? {
        get { withLock { _sdpRecord } }
        set { withLock { _sdpRecord = newValue } }
    }

    var notification: IOBluetoothUserNotification? {
        get { withLock { _notification } }
        set { withLock { _notification = newValue } }
    }

    var listeningChannel: BluetoothRFCOMMChannelID? {
        get { withLock { _listeningChannel } }
        set { withLock { _listeningChannel = newValue } }
    }

    var lastError: String? {
        get { withLock { _lastError } }
        set { withLock { _lastError = newValue } }
    }

    /// Lock-held raw accessors used while composing atomic state changes.
    var channelLockedValue: IOBluetoothRFCOMMChannel? { _channel }

    func setChannelLockedValue(_ channel: IOBluetoothRFCOMMChannel?) { _channel = channel }

    func setConnectedLockedValue(_ value: Bool) { _connected = value }

    func isLinkOpen() -> Bool {
        withLock { _connected && _channel?.isOpen() == true }
    }

    /// Must be called while already holding the lock.
    func connectedAndOpenLocked() -> Bool {
        _connected && _channel?.isOpen() == true
    }

    func resetDecoder() {
        withLock { _decoder = FrameDecoder() }
    }

    func appendAndDrain(_ bytes: Data) -> [WireFrame] {
        withLock {
            _decoder.append(bytes)
            var frames: [WireFrame] = []
            while let frame = try? _decoder.nextFrame() {
                frames.append(frame)
            }
            return frames
        }
    }
}

/// High-throughput, continuous Bluetooth Classic RFCOMM stream transport.
///
/// All IOBluetooth calls run on the main run loop (publishing the SDP record,
/// registering channel-open notifications, opening channels, and writing), because
/// IOBluetooth objects are bound to the run loop they were created on. The previous
/// implementation scheduled these on a private `DispatchQueue`, which is why real
/// MacBook ↔ Galaxy hardware never completed the RFCOMM handshake.
public final class MacBtRfcommTransport: NSObject, IOBluetoothRFCOMMChannelDelegate, @unchecked Sendable {
    public static let sharedSppUuid = "00001101-0000-1000-8000-00805F9B34FB"
    public static let linkMeServiceUuid = "4C4D0001-0000-1000-8000-00805F9B34FB"
    public static let serviceName = "LinkMeBridge"
    public static let defaultChannelID: BluetoothRFCOMMChannelID = 1

    private let state = RfcommState()

    public var onConnected: (@Sendable () -> Void)?
    public var onDisconnected: (@Sendable () -> Void)?
    public var onFrameReceived: (@Sendable (WireFrame) -> Void)?
    public var onDiagnostic: (@Sendable (String) -> Void)?

    public var isConnected: Bool {
        state.isLinkOpen()
    }

    public override init() {
        super.init()
    }

    deinit {
        stop()
    }

    /// Host controller address in canonical `AA:BB:CC:DD:EE:FF` form (cached).
    public static func hostBluetoothAddress() -> String? {
        BluetoothAddressResolver.shared.resolveLocalBluetoothMacAddress()
    }

    public var localBluetoothAddress: String? {
        Self.hostBluetoothAddress()
    }

    /// Channel the SDP record was actually published on, if listening.
    public var listeningChannelID: BluetoothRFCOMMChannelID? {
        state.listeningChannel
    }

    public var diagnosticsSnapshot: RfcommDiagnostics {
        let channel = state.channel
        return RfcommDiagnostics(
            localAddress: BluetoothAddressResolver.shared.cachedAddressOnly(),
            listeningChannel: state.listeningChannel,
            isListening: state.listeningChannel != nil,
            isConnected: state.connected && channel?.isOpen() == true,
            lastError: state.lastError
        )
    }

    // MARK: - Inbound RFCOMM server

    /// Publishes the Link-Me SDP record (`LinkMeBridge`, SPP `0x1101` plus the
    /// Link-Me 128-bit UUID) and listens for incoming RFCOMM channels.
    @discardableResult
    public func startListening(channelID: BluetoothRFCOMMChannelID = defaultChannelID) -> Bool {
        runOnMain { [self] in
            self.stopInternalMain()
            guard let linkMeUUID = Self.sdpUUID128(Self.linkMeServiceUuid) else {
                self.record("RFCOMM: Invalid Link-Me service UUID constant")
                return false
            }

            let candidates = Self.channelCandidates(preferred: channelID)
            for candidate in candidates {
                let serviceDict: [String: Any] = [
                    "0100 - ServiceName*": Self.serviceName,
                    "0001 - ServiceClassIDList": [
                        IOBluetoothSDPUUID(uuid16: 0x1101), // Serial Port Profile
                        linkMeUUID
                    ],
                    "0004 - ProtocolDescriptorList": [
                        [
                            IOBluetoothSDPUUID(uuid16: 0x0100) // L2CAP
                        ],
                        [
                            IOBluetoothSDPUUID(uuid16: 0x0003), // RFCOMM
                            NSNumber(value: candidate)
                        ]
                    ]
                ]

                guard let record = IOBluetoothSDPServiceRecord.publishedServiceRecord(with: serviceDict) else {
                    self.record("RFCOMM: SDP publish rejected on channel \(candidate)")
                    continue
                }

                var assigned: BluetoothRFCOMMChannelID = 0
                let readBack = record.getRFCOMMChannelID(&assigned)
                let effective = (readBack == kIOReturnSuccess && assigned > 0) ? assigned : candidate

                let notification = IOBluetoothRFCOMMChannel.register(
                    forChannelOpenNotifications: self,
                    selector: #selector(self.channelOpenedNotification(_:channel:)),
                    withChannelID: effective,
                    direction: kIOBluetoothUserNotificationChannelDirectionIncoming
                )

                if notification == nil {
                    record.remove()
                    self.record("RFCOMM: Channel-open notification registration failed (ch \(effective))")
                    continue
                }

                state.sdpRecord = record
                state.notification = notification
                state.listeningChannel = effective
                state.lastError = nil
                self.record("RFCOMM: SDP published as \"\(Self.serviceName)\" • Listening Ch \(effective)")
                return true
            }

            state.listeningChannel = nil
            self.record("RFCOMM: Could not publish an SDP/RFCOMM listener on any channel")
            return false
        }
    }

    @objc private func channelOpenedNotification(
        _ notification: IOBluetoothUserNotification,
        channel: IOBluetoothRFCOMMChannel
    ) {
        let peer = channel.getDevice()?.nameOrAddress ?? "unknown"
        record("RFCOMM: Incoming channel from \(peer)")
        attachChannel(channel, direction: "inbound")
    }

    // MARK: - Outbound RFCOMM client

    /// Starts an asynchronous RFCOMM dial to a peer. Returns `true` when the open
    /// request was started; completion is reported through `onConnected` /
    /// `onDiagnostic`. macOS must dial Android (not only wait) because inbound
    /// RFCOMM to unbonded Macs is often blocked by the OS.
    @discardableResult
    public func connect(toAddress address: String, channelID: BluetoothRFCOMMChannelID = defaultChannelID) -> Bool {
        guard let normalized = BluetoothAddressResolver.normalize(address) else {
            record("RFCOMM: Invalid Bluetooth address \"\(address)\"")
            return false
        }
        return runOnMain {
            let device = IOBluetoothDevice(addressString: normalized.replacingOccurrences(of: ":", with: "-"))
            guard let device else {
                self.record("RFCOMM: IOBluetoothDevice lookup failed for \(normalized)")
                return false
            }
            return self.openChannel(to: device, fallbackChannelID: channelID)
        }
    }

    /// Dials bonded Android devices (Galaxy/Samsung first) so the Mac proactively
    /// links to the phone's RFCOMM listener after pairing or on launch.
    @discardableResult
    public func connectToPairedAndroidDevices(limit: Int = 3) -> Bool {
        runOnMain {
            let paired = (IOBluetoothDevice.pairedDevices() ?? [])
                .compactMap { $0 as? IOBluetoothDevice }
            guard !paired.isEmpty else {
                self.record("RFCOMM: No bonded Bluetooth devices found on this Mac")
                return false
            }
            let ranked = paired.sorted { lhs, rhs in
                Self.isLikelyAndroid(lhs) && !Self.isLikelyAndroid(rhs)
            }
            for device in ranked.prefix(max(1, limit)) {
                let name = device.nameOrAddress
                self.record("RFCOMM: Trying bonded peer \(name) (\(device.addressString ?? "?"))")
                if self.openChannel(to: device, fallbackChannelID: Self.defaultChannelID) {
                    return true
                }
            }
            return false
        }
    }

    /// Ends every candidate on the Mac that is currently bonded but not linked,
    /// returning the addresses that accepted a dial.
    public func probeBondedAddresses() -> [String] {
        runOnMain {
            ((IOBluetoothDevice.pairedDevices() ?? []).compactMap { $0 as? IOBluetoothDevice })
                .compactMap { $0.addressString }
        }
    }

    private func openChannel(to device: IOBluetoothDevice, fallbackChannelID: BluetoothRFCOMMChannelID) -> Bool {
        let targetChannel = sdpChannel(for: device) ?? fallbackChannelID
        var channel: IOBluetoothRFCOMMChannel?
        let result = device.openRFCOMMChannelAsync(&channel, withChannelID: targetChannel, delegate: self)
        guard result == kIOReturnSuccess else {
            let message = "RFCOMM: open async to \(device.nameOrAddress) failed (IOReturn \(result))"
            state.lastError = message
            record(message)
            return false
        }
        record("RFCOMM: Dialing \(device.nameOrAddress) on Ch \(targetChannel)…")
        return true
    }

    private func sdpChannel(for device: IOBluetoothDevice) -> BluetoothRFCOMMChannelID? {
        var records: [IOBluetoothSDPServiceRecord?] = []
        if let uuid = Self.sdpUUID128(Self.linkMeServiceUuid) {
            records.append(device.getServiceRecord(for: uuid))
        }
        records.append(device.getServiceRecord(for: IOBluetoothSDPUUID(uuid16: 0x1101)))
        for case let record? in records {
            var channel: BluetoothRFCOMMChannelID = 0
            if record.getRFCOMMChannelID(&channel) == kIOReturnSuccess, channel > 0 {
                return channel
            }
        }
        return nil
    }

    private func attachChannel(_ channel: IOBluetoothRFCOMMChannel, direction: String) {
        let previous: IOBluetoothRFCOMMChannel? = state.withLock {
            let old = state.channelLockedValue
            state.setChannelLockedValue(channel)
            state.setConnectedLockedValue(true)
            return old
        }
        if let previous, previous != channel {
            previous.setDelegate(nil)
            previous.close()
        }
        state.channel = channel
        state.connected = true
        state.lastError = nil
        state.resetDecoder()
        channel.setDelegate(self)
        record("RFCOMM: \(direction.capitalized) channel attached (Ch \(channel.getID()))")
        onConnected?()
    }

    // MARK: - Streaming

    @discardableResult
    public func sendFrame(_ frame: WireFrame) -> Bool {
        sendData(frame.encode())
    }

    /// Writes framed bytes to the RFCOMM stream in 4 KB chunks on the main run loop.
    public func sendData(_ data: Data) -> Bool {
        runOnMain { [self] in
            guard state.connected, let channel = state.channel, channel.isOpen() else {
                return false
            }
            var offset = 0
            let total = data.count
            let chunkSize = 4096
            while offset < total {
                let thisChunk = min(chunkSize, total - offset)
                let slice = data.subdata(in: offset..<(offset + thisChunk))
                let result: IOReturn = slice.withUnsafeBytes { raw -> IOReturn in
                    guard let base = raw.baseAddress else { return kIOReturnBadArgument }
                    return channel.writeSync(UnsafeMutableRawPointer(mutating: base), length: UInt16(thisChunk))
                }
                if result != kIOReturnSuccess {
                    let message = "RFCOMM: writeSync failed with IOReturn \(result)"
                    state.lastError = message
                    self.record(message)
                    return false
                }
                offset += thisChunk
            }
            return true
        }
    }

    public func stop() {
        runOnMain {
            self.stopInternalMain()
        }
    }

    private func stopInternalMain() {
        if let notification = state.notification {
            notification.unregister()
        }
        state.notification = nil
        if let record = state.sdpRecord {
            record.remove()
        }
        state.sdpRecord = nil
        if let channel = state.channel {
            channel.setDelegate(nil)
            channel.close()
        }
        state.channel = nil
        state.connected = false
        state.listeningChannel = nil
        state.resetDecoder()
    }

    // MARK: - IOBluetoothRFCOMMChannelDelegate

    public func rfcommChannelOpenComplete(_ rfcommChannel: IOBluetoothRFCOMMChannel!, status error: IOReturn) {
        guard let rfcommChannel else { return }
        if error == kIOReturnSuccess {
            attachChannel(rfcommChannel, direction: "outbound")
        } else {
            let peer = rfcommChannel.getDevice()?.nameOrAddress ?? "peer"
            let message = "RFCOMM: Open to \(peer) failed (IOReturn \(error))"
            state.lastError = message
            record(message)
        }
    }

    public func rfcommChannelData(
        _ rfcommChannel: IOBluetoothRFCOMMChannel!,
        data dataPointer: UnsafeMutableRawPointer!,
        length dataLength: Int
    ) {
        guard let dataPointer, dataLength > 0 else { return }
        let bytes = Data(bytes: dataPointer, count: dataLength)
        for frame in state.appendAndDrain(bytes) {
            onFrameReceived?(frame)
        }
    }

    public func rfcommChannelClosed(_ rfcommChannel: IOBluetoothRFCOMMChannel!) {
        guard let rfcommChannel, state.channel == rfcommChannel else { return }
        state.channel = nil
        state.connected = false
        record("RFCOMM: Channel closed by peer")
        onDisconnected?()
    }

    public func rfcommChannelWriteComplete(
        _ rfcommChannel: IOBluetoothRFCOMMChannel!,
        refcon: UnsafeMutableRawPointer!,
        status: IOReturn
    ) {
        if status != kIOReturnSuccess {
            record("RFCOMM: Async write completed with IOReturn \(status)")
        }
    }

    // MARK: - Helpers

    private func runOnMain<T>(_ work: @escaping () -> T) -> T {
        if Thread.isMainThread {
            return work()
        }
        return DispatchQueue.main.sync(execute: work)
    }

    private func record(_ message: String) {
        onDiagnostic?(message)
    }

    private static func channelCandidates(preferred: BluetoothRFCOMMChannelID) -> [BluetoothRFCOMMChannelID] {
        var seen = Set<BluetoothRFCOMMChannelID>()
        var ordered: [BluetoothRFCOMMChannelID] = []
        for candidate in [preferred] + Array(1...12).map({ BluetoothRFCOMMChannelID($0) }) where seen.insert(candidate).inserted {
            ordered.append(candidate)
        }
        return ordered
    }

    private static func isLikelyAndroid(_ device: IOBluetoothDevice) -> Bool {
        guard let name = device.name?.lowercased() else { return false }
        return ["galaxy", "samsung", "sm-", "android", "pixel", "oneplus", "xiaomi", "redmi", "oppo", "vivo"]
            .contains { name.contains($0) }
    }

    private static func sdpUUID128(_ uuidString: String) -> IOBluetoothSDPUUID? {
        let hex = uuidString.replacingOccurrences(of: "-", with: "")
        guard hex.count == 32, let data = Data(hexString: hex), data.count == 16 else { return nil }
        return IOBluetoothSDPUUID(data: data)
    }
}
