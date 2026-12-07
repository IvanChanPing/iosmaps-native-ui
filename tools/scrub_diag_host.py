#!/usr/bin/env python3
"""Purpose: after importing iOSMapsREA app sources, replace the hard-coded box diagnostics address with the
build-time BuildConfig.DIAG_HOST (blank in public builds) and guard every sink so a blank host turns logging off.
Invocation: python3 -I tools/scrub_diag_host.py  (from repo root, after each re-import of app/ from upstream).
Idempotent: skips edits already applied; fails loudly if an expected anchor is missing (upstream changed)."""
import os, re, pathlib, sys
# The address itself is never stored in this public repo: pass it in, e.g. SCRUB_HOST=https://host python3 -I tools/scrub_diag_host.py
H = os.environ.get('SCRUB_HOST') or sys.exit('set SCRUB_HOST to the literal host being scrubbed')
J = 'app/src/main/java/com/iosmaps/rea/'
def sub(path, pairs):
    p = pathlib.Path(path); s = p.read_text()
    for a, b in pairs:
        if b in s: continue
        if a not in s: sys.exit(f"MISSING anchor in {path}: {a[:80]}")
        s = s.replace(a, b)
    p.write_text(s)
sub('app/build.gradle.kts', [
 ('        buildConfigField("boolean", "DIAG", (project.findProperty("iosmapsDiag")?.toString() ?: "true"))',
  '        // Diagnostics host (box collector) is injected at build time from env IOSMAPS_DIAG_HOST (GitHub secret in\n'
  '        // private diagnostic builds); public builds leave it blank and every uploader stays off (no address in the repo).\n'
  '        val diagHost = providers.environmentVariable("IOSMAPS_DIAG_HOST").orElse("").get().trimEnd(\'/\')\n'
  '        require(diagHost.isEmpty() || diagHost.matches(Regex("https://[A-Za-z0-9._:-]+")))\n'
  '        buildConfigField("String", "DIAG_HOST", "\\"$diagHost\\"")\n'
  '        buildConfigField("boolean", "DIAG", ((project.findProperty("iosmapsDiag")?.toString() ?: "true").toBoolean() && diagHost.isNotEmpty()).toString())'),
 ('        applicationId = "com.iosmaps.rea"',
  '        // Standalone app (installs next to iOSMapsREA, never over it); namespace/R package stays com.iosmaps.rea.\n'
  '        applicationId = "com.iosmaps.nativeui"'),
])
for p in pathlib.Path(J).rglob('*.kt'):
    s = p.read_text()
    if H not in s: continue
    s = s.replace('"' + H, '"${BuildConfig.DIAG_HOST}').replace(H, '<DIAG_HOST>')
    s = re.sub(r'const val (\w+ = "\$\{BuildConfig\.DIAG_HOST\})', r'val \1', s)
    if 'package com.iosmaps.rea\n' not in s and 'import com.iosmaps.rea.BuildConfig' not in s:
        s = s.replace('\nimport ', '\nimport com.iosmaps.rea.BuildConfig\nimport ', 1)
    p.write_text(s)
sub(J + 'IosMapsApp.kt', [
 ('        super.attachBaseContext(base)\n        initAcra {', '        super.attachBaseContext(base)\n        if (BuildConfig.DIAG_HOST.isNotEmpty()) initAcra {'),
 ('        DiagLog.rum = runCatching {', '        DiagLog.rum = if (BuildConfig.DIAG_HOST.isEmpty()) null else runCatching {'),
])
sub(J + 'Outbox.kt', [('    fun add(c: Context, src: File, name: String) {\n',
 '    fun add(c: Context, src: File, name: String) {\n        if (BuildConfig.DIAG_HOST.isEmpty()) { src.delete(); return } // public build: no collector configured\n')])
for f in list(pathlib.Path('.').glob('*.md')) + list(pathlib.Path('docs').rglob('*.md')):
    f.write_text(f.read_text().replace(H, '<DIAG_HOST>'))
print("scrub ok")
