# Speaks testdata/interjections/spec.json with Windows TTS, then assembles the dialogs.
# Usage (from the repo root): pwsh -File testdata/interjections/generate.ps1
# Audio goes to datasets/interjections (not in git). Set CAPTIONS_REPO to write into another checkout.
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = if ($env:CAPTIONS_REPO) { $env:CAPTIONS_REPO } else { Resolve-Path (Join-Path $here "../..") }
$clips = Join-Path $root "datasets/interjections/clips"
New-Item -ItemType Directory -Force $clips | Out-Null

Add-Type -AssemblyName System.Speech
$synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
$fmt = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000,
    [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen,
    [System.Speech.AudioFormat.AudioChannel]::Mono)
function Speak([string]$voice, [string]$text, [string]$path) {
    if (Test-Path $path) { return }
    $synth.SelectVoice($voice); $synth.Rate = 0
    $synth.SetOutputToWaveFile($path, $fmt); $synth.Speak($text); $synth.SetOutputToNull()
}

$spec = Get-Content (Join-Path $here "spec.json") -Raw -Encoding UTF8 | ConvertFrom-Json
for ($i = 0; $i -lt $spec.dialogs.Count; $i++) {
    $d = $spec.dialogs[$i]
    Speak $spec.voices.($d.main) $d.a (Join-Path $clips ("d{0:D2}_a.wav" -f $i))
    Speak $spec.voices.($d.main) $d.b (Join-Path $clips ("d{0:D2}_b.wav" -f $i))
}
foreach ($v in $spec.voices.PSObject.Properties) {
    for ($k = 0; $k -lt $spec.interjections.Count; $k++) {
        Speak $v.Value $spec.interjections[$k] (Join-Path $clips ("i_{0}_{1:D2}.wav" -f $v.Name, $k))
    }
}
python (Join-Path $here "make_interjections.py") (Join-Path $root "datasets/interjections")
