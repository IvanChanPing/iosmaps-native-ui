package com.iosmaps.rea

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Purpose: app-owned first-trip consent and process-recovery entry, outside hidden browse chrome.
 * Invocation: MainActivity composition; actions return to its single permission/start gate.
 * Contract: safety text/key match MapActivity; only OK acknowledges. Resume is explicit, never automatic.
 * Visual: existing PillDialog tween and glass, font, corner and appearance tokens.
 * Verification: plan/source review; exercise real OK/Resume/Close after implementation. */
@Composable
internal fun NativeNavigationPrompts(safety: Boolean, onSafetyOk: () -> Unit,
    resumeName: String?, onResume: () -> Unit, onDismissResume: () -> Unit) {
    PillDialog(safety, {}) {
        Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(ChromeGlass.panelCorner), fill = 0.97f).padding(20.dp)) {
            BasicText("Getting There Safely", style = TextStyle(fontFamily = MapsTypography.family,
                fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MapsAppearance.foreground))
            BasicText("Be safe and pay attention to your surroundings. Always observe posted signs and local laws.",
                Modifier.padding(vertical = 12.dp), style = TextStyle(fontFamily = MapsTypography.family,
                    fontSize = 17.sp, color = MapsAppearance.secondary))
            CollectionAction("OK", onClick = onSafetyOk)
        }
    }
    if (resumeName != null) Box(Modifier.fillMaxSize()) {
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth()
            .padding(horizontal = ChromeGlass.panelInset)
            .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + ChromeGlass.panelInset)
            .glass(RoundedCornerShape(ChromeGlass.panelCorner)).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onResume),
                contentAlignment = Alignment.CenterStart) {
                BasicText("Resume Route to $resumeName", style = TextStyle(fontFamily = MapsTypography.family,
                    fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = ChromeGlass.blue))
            }
            CircleIconButton(R.drawable.sf_xmark, "Dismiss resume route", onDismissResume, iconHeight = 13.dp, size = 36.dp)
        }
    }
}
