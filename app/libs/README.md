# Local Binary AAR Dependencies

`app/libs/*.aar` binaries are excluded from Git via `.gitignore` so large native AARs are never committed to repository history.

## Sherpa-ONNX Android AAR (`sherpa-onnx-1.12.20.aar`)

- **Version**: `v1.12.20`
- **Download URL**: `https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.20/sherpa-onnx-1.12.20.aar`
- **Target Path**: `app/libs/sherpa-onnx-1.12.20.aar`

### Local Download (Windows PowerShell)

```powershell
curl.exe -sSL -f -L -o app/libs/sherpa-onnx-1.12.20.aar `
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.20/sherpa-onnx-1.12.20.aar"
```

### CI Download

`.github/workflows/ci-build.yml` automatically downloads and caches `app/libs/sherpa-onnx-1.12.20.aar` before invoking Gradle.
