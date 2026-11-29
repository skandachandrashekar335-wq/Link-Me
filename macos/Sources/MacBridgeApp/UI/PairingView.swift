import AppKit
import Combine
import MacBridgeCore
import SwiftUI

/// Pairing sheet for the Bluetooth code handshake: the Mac shows a 6-digit code, the phone
/// user types it, and the phone submits PAIR_COMMIT once it matches.
struct PairingView: View {
    @ObservedObject var viewModel: BridgeDashboardViewModel

    private var pal: StudioThemePalette { viewModel.palette }

    var body: some View {
        VStack(spacing: 14) {
            Text("X25519 // BLUETOOTH PAIRING")
                .font(.system(size: 10, weight: .bold, design: .monospaced))
                .foregroundStyle(pal.primaryAccent)

            Text("Pair Android Device")
                .font(.system(size: 18, weight: .bold))
                .foregroundStyle(pal.onSurface)

            HStack(spacing: 10) {
                Image(systemName: viewModel.peripheralDiagnostics.isAdvertising
                      ? "dot.radiowaves.left.and.right"
                      : "exclamationmark.triangle")
                    .font(.system(size: 26, weight: .light))
                    .foregroundStyle(viewModel.peripheralDiagnostics.isAdvertising ? pal.primaryAccent : pal.secondaryText)
                Text(viewModel.peripheralDiagnostics.isAdvertising
                     ? "Advertising as \(viewModel.preferences.normalizedAlias)"
                     : "Bluetooth is not advertising")
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(pal.secondaryText)
            }
            .padding(12)
            .frame(maxWidth: .infinity)
            .background(RoundedRectangle(cornerRadius: 12).fill(pal.surfaceLow))

            if let approval = viewModel.pendingApproval {
                VStack(spacing: 8) {
                    Text("\(approval.peerDeviceName) wants to pair")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(pal.onSurface)
                    Text(formatSas(approval.sasCode))
                        .font(.system(size: 32, weight: .bold, design: .monospaced))
                        .tracking(5)
                        .foregroundStyle(pal.secondaryAccent)
                    Text("Type this code on the phone to finish pairing.")
                        .font(.system(size: 11))
                        .foregroundStyle(pal.secondaryText)
                }
                .padding(14)
                .frame(maxWidth: .infinity)
                .liquidGlassCard(pal, cornerRadius: 14, highlighted: true)
            } else {
                Text("Open Link-Me on your Android device, choose Pair, then pick this Mac.")
                    .font(.system(size: 11))
                    .foregroundStyle(pal.secondaryText)
                    .multilineTextAlignment(.center)
            }

            VStack(alignment: .leading, spacing: 6) {
                ForEach(Array([
                    (1, "1. Phone found this Mac"),
                    (2, "2. Bluetooth linked"),
                    (3, "3. Code verified"),
                    (4, "4. Paired & synced")
                ].enumerated()), id: \.offset) { _, row in
                    let done = viewModel.pairingStep > row.0 || (viewModel.pairingStep == 4 && row.0 == 4)
                    let active = viewModel.pairingStep == row.0
                    HStack(spacing: 8) {
                        Image(systemName: done ? "checkmark.circle.fill" : (active ? "dot.radiowaves.left.and.right" : "circle"))
                            .font(.system(size: 11))
                            .foregroundStyle(done ? pal.secondaryAccent : (active ? pal.primaryAccent : pal.secondaryText))
                        Text(row.1)
                            .font(.system(size: 11, weight: (done || active) ? .semibold : .regular, design: .monospaced))
                            .foregroundStyle((done || active) ? pal.onSurface : pal.secondaryText)
                        Spacer()
                    }
                }
                Text(viewModel.pairingStepMessage)
                    .font(.system(size: 10, design: .monospaced))
                    .foregroundStyle(pal.secondaryAccent)
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 12).fill(pal.surfaceLow))

            HStack(spacing: 10) {
                Button("Restart Pairing") {
                    Task { await viewModel.refreshPairingSession() }
                }
                .buttonStyle(.bordered)
                Button("Close") {
                    viewModel.rejectPairing()
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(22)
        .frame(width: 380)
        .background(pal.surface)
        .foregroundStyle(pal.onSurface)
    }

    private func formatSas(_ code: String) -> String {
        guard code.count == 6 else { return code }
        let mid = code.index(code.startIndex, offsetBy: 3)
        return "\(code[code.startIndex..<mid]) \(code[mid...])"
    }
}
