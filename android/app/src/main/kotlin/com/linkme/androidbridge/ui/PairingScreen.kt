package com.linkme.androidbridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linkme.androidbridge.core.crypto.IdentityManager
import com.linkme.androidbridge.core.prefs.BridgePreferencesStore
import com.linkme.androidbridge.core.transport.NearbyPairingPeer
import com.linkme.androidbridge.core.transport.PairingGattClient
import com.linkme.androidbridge.core.transport.PairingLinkState
import com.linkme.androidbridge.ui.theme.LocalBridgePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.os.Build

/**
 * Two-step Bluetooth pairing: pick the Mac that appears nearby, then type the 6-digit code
 * that Mac is showing. The code is the ECDH-derived SAS, so it can only match when both
 * devices hold the same ephemeral keys — no QR camera, no TCP port guesswork.
 */
@Composable
fun PairingScreen(
    onPaired: (
        deviceId: String,
        deviceName: String,
        pinnedCertSha256: String,
        sharedBleSecret: ByteArray,
        bluetoothSessionKey: ByteArray,
        onPersisted: () -> Unit
    ) -> Unit,
    onOpenHome: () -> Unit
) {
    val context = LocalContext.current
    val pal = LocalBridgePalette.current

    var localDeviceId by remember { mutableStateOf("") }
    var localCertSha256 by remember { mutableStateOf("") }
    var localName by remember { mutableStateOf("") }
    var client by remember { mutableStateOf<PairingGattClient?>(null) }
    var typedCode by remember { mutableStateOf("") }
    var screenError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val identity = withContext(Dispatchers.IO) {
            runCatching { IdentityManager(useAndroidKeyStore = true).loadOrCreateIdentity() }.getOrNull()
        }
        val alias = BridgePreferencesStore.forContext(context).state.value.deviceAlias
        val hardwareModel = if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) {
            Build.MODEL
        } else {
            "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        }
        localDeviceId = identity?.deviceId ?: ""
        localCertSha256 = identity?.certificateSha256Hex ?: ""
        localName = if (alias.isBlank() || alias == "AndroidBridge") hardwareModel else "$alias ($hardwareModel)"
        if (localDeviceId.isNotEmpty() && localCertSha256.length == 64) {
            val created = PairingGattClient(
                context = context,
                identityDeviceId = localDeviceId,
                identityCertSha256 = localCertSha256,
                localDeviceName = localName
            )
            client = created
            created.startDiscovery()
        } else {
            screenError = "This device has no pairing identity yet — reopen the app and try again"
        }
    }

    DisposableEffect(Unit) {
        onDispose { client?.close() }
    }

    val nearby = client?.nearby?.collectAsState()?.value.orEmpty()
    val linkState = client?.state?.collectAsState()?.value ?: PairingLinkState.Idle

    LaunchedEffect(linkState) {
        val st = linkState
        if (st is PairingLinkState.AwaitingCode) {
            typedCode = ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    "SECURE PAIRING",
                    fontSize = 10.sp,
                    letterSpacing = 0.7.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = pal.primaryAccent
                )
                Text("Connect to a Mac", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = pal.onSurface)
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(pal.surfaceHigh)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    Icons.Rounded.Bluetooth,
                    contentDescription = null,
                    tint = pal.secondaryAccent,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    if (linkState is PairingLinkState.Scanning) "Scanning" else "Ready",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = pal.onSurface
                )
            }
        }

        when (val st = linkState) {
            is PairingLinkState.AwaitingCode -> {
                CodeEntryCard(
                    peerName = st.deviceName,
                    typed = typedCode,
                    mismatch = st.mismatch,
                    onTyped = {
                        typedCode = it
                        if (st.mismatch) client?.clearMismatch()
                    },
                    onSubmit = { client?.submitCode(typedCode) },
                    onCancel = {
                        typedCode = ""
                        client?.reset()
                        client?.startDiscovery()
                    }
                )
            }

            is PairingLinkState.Connecting -> {
                StatusCard(
                    title = "Linking to ${st.peerName}",
                    detail = "Opening the encrypted Bluetooth channel…",
                    spinning = true
                )
            }

            is PairingLinkState.Committing -> {
                StatusCard(
                    title = "Confirming with ${st.peerName}",
                    detail = "Code accepted — waiting for your Mac to trust this phone…",
                    spinning = true
                )
            }

            is PairingLinkState.Paired -> {
                LaunchedEffect(st) {
                    onPaired(
                        st.deviceId,
                        st.deviceName,
                        st.certSha256,
                        st.sharedBleSecret,
                        st.sessionKey
                    ) { typedCode = "" }
                }
                StatusCard(
                    title = "Paired with ${st.deviceName}",
                    detail = "Clipboard, files, notifications and mirroring are ready.",
                    spinning = false,
                    success = true
                )
                Button(
                    onClick = onOpenHome,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = pal.primaryAccent)
                ) {
                    Text("Done", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }

            is PairingLinkState.Failed -> {
                StatusCard(title = "Pairing stopped", detail = st.message, spinning = false, failure = true)
                Button(
                    onClick = {
                        screenError = null
                        client?.reset()
                        client?.startDiscovery()
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = pal.primaryAccent)
                ) {
                    Text("Scan again", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }

            PairingLinkState.Idle, PairingLinkState.Scanning -> {
                NearbyList(
                    peers = nearby,
                    onSelect = { peer -> client?.connectTo(peer) },
                    onRefresh = {
                        screenError = null
                        client?.startDiscovery()
                    }
                )
            }
        }

        (screenError ?: (linkState as? PairingLinkState.Failed)?.message)?.let { message ->
            if (linkState !is PairingLinkState.Failed) {
                Text(
                    message,
                    color = Color(0xFFFF453A),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        OutlinedButton(
            onClick = {
                client?.close()
                onOpenHome()
            },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = CircleShape,
            border = BorderStroke(1.dp, pal.outlineVariant)
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, tint = Color(0xFFFF453A))
            Spacer(modifier = Modifier.size(8.dp))
            Text("Cancel", color = Color(0xFFFF453A), fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun NearbyList(
    peers: List<NearbyPairingPeer>,
    onSelect: (NearbyPairingPeer) -> Unit,
    onRefresh: () -> Unit
) {
    val pal = LocalBridgePalette.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = pal.surfaceLow),
        border = BorderStroke(1.dp, pal.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "NEARBY MACS",
                    fontSize = 10.sp,
                    letterSpacing = 0.6.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = pal.secondaryText
                )
                Text(
                    "Refresh",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = pal.primaryAccent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onRefresh)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            if (peers.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        color = pal.primaryAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        "Open Link-Me on your Mac and keep both devices close. Macs appear here as soon as they advertise.",
                        fontSize = 11.sp,
                        color = pal.secondaryText
                    )
                }
            } else {
                peers.forEach { peer ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(pal.surfaceContainer)
                            .clickable { onSelect(peer) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(pal.primaryAccent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.LaptopMac, contentDescription = null, tint = pal.activeCardLight)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(peer.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = pal.onSurface)
                            Text(
                                "${peer.address} • ${peer.rssi} dBm",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = pal.secondaryText
                            )
                        }
                        Text("Pair", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = pal.primaryAccent)
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeEntryCard(
    peerName: String,
    typed: String,
    mismatch: Boolean,
    onTyped: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit
) {
    val pal = LocalBridgePalette.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = pal.surfaceLow),
        border = BorderStroke(1.dp, pal.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(pal.primaryAccent.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.BluetoothSearching, contentDescription = null, tint = pal.activeCardLight)
                }
                Column {
                    Text(
                        "CODE VERIFICATION",
                        fontSize = 10.sp,
                        letterSpacing = 0.7.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = pal.primaryAccent
                    )
                    Text(peerName, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = pal.onSurface)
                }
            }

            Text(
                "Your Mac is showing a 6-digit code. Type it here to finish pairing.",
                fontSize = 12.sp,
                color = pal.secondaryText,
                textAlign = TextAlign.Start
            )

            OutlinedTextField(
                value = typed,
                onValueChange = { input ->
                    val digits = input.filter { it.isDigit() }.take(6)
                    onTyped(digits)
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontSize = 26.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 8.sp,
                    textAlign = TextAlign.Center
                ),
                label = { Text("6-digit code") },
                isError = mismatch,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = pal.surfaceLowest,
                    unfocusedContainerColor = pal.surfaceLowest,
                    focusedTextColor = pal.onSurface,
                    unfocusedTextColor = pal.onSurface,
                    focusedBorderColor = pal.primaryAccent,
                    unfocusedBorderColor = pal.outlineVariant
                )
            )

            if (mismatch) {
                Text(
                    "That code does not match the one on your Mac.",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFFF453A)
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = pal.secondaryAccent, modifier = Modifier.size(13.dp))
                Text(
                    "X25519 key agreement • code derived on both devices",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = pal.secondaryText
                )
            }

            Button(
                onClick = onSubmit,
                enabled = typed.length == 6,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = pal.primaryAccent)
            ) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = Color.White)
                Spacer(modifier = Modifier.size(8.dp))
                Text("Pair", color = Color.White, fontWeight = FontWeight.SemiBold)
            }

            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
                shape = CircleShape,
                border = BorderStroke(1.dp, pal.outlineVariant)
            ) {
                Text("Back to nearby Macs", color = pal.secondaryText, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StatusCard(
    title: String,
    detail: String,
    spinning: Boolean,
    success: Boolean = false,
    failure: Boolean = false
) {
    val pal = LocalBridgePalette.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = pal.surfaceLow),
        border = BorderStroke(1.dp, pal.outlineVariant)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when {
                spinning -> CircularProgressIndicator(
                    color = pal.primaryAccent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp)
                )
                success -> Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = pal.secondaryAccent)
                failure -> Icon(Icons.Rounded.Close, contentDescription = null, tint = Color(0xFFFF453A))
            }
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = pal.onSurface)
            Text(
                detail,
                fontSize = 12.sp,
                color = if (failure) Color(0xFFFF453A) else pal.secondaryText,
                textAlign = TextAlign.Center
            )
        }
    }
}
