# Lensmax

Câmera para Android com controles manuais, RAW, vídeo 4K e retoque com IA.

## Baixar

**[⬇ Baixar a versão mais recente (lensmax.apk)](https://github.com/cassyanonunes-cpu/Lensxmax/releases/latest/download/lensmax.apk)**

Página da versão com instruções: https://github.com/cassyanonunes-cpu/Lensxmax/releases/latest

Requer Android 10 ou mais novo. Na primeira instalação, permita "instalar apps desconhecidos" para o navegador;
se o Play Protect avisar que o app é desconhecido, toque em *Mais detalhes → Instalar assim mesmo*.

---


## Estrutura

```
app/src/main/java/com/lensmax/camera/
├── CameraApp.kt                 Application + AppContainer (DI manual, escopo do pipeline)
├── MainActivity.kt
├── core/camera/
│   ├── CameraManager.kt         Preview + ImageCapture + ImageAnalysis, Camera2 interop, tap-to-focus
│   ├── CameraCapabilities.kt    Checagem de hardware (nível, MANUAL_SENSOR, RAW, ranges)
│   └── CameraModels.kt          CaptureFormat, Telemetry, ManualSettings, Histogram, CapturedFrame
├── core/ai/
│   └── ImageEnhancer.kt         Contrato para o LiteRT (próximo passo)
├── core/pipeline/
│   ├── CapturePipeline.kt       Fila pós-captura (salva original → IA → salva aprimorada)
│   └── MediaStoreSaver.kt       Pictures/Lensmax, EXIF, saída RAW/DNG
└── feature/viewfinder/
    ├── CameraViewModel.kt
    └── CameraScreen.kt          Visor, HUD, histograma, painel PRO, obturador
```

## Compilar e rodar no aparelho

1. **Android Studio** (versão estável atual) → *New Project* → **Empty Activity** (Compose).
   Package name: `com.lensmax.camera`, Minimum SDK: **API 29**. O assistente já configura
   AGP, Kotlin e os plugins `android.application` / `kotlin.compose` no `libs.versions.toml`.
2. Copie a pasta `app/src/main/` deste pacote por cima da do projeto e substitua o
   `app/build.gradle.kts` (ajuste os aliases do bloco `plugins {}` se o template tiver nomes diferentes).
   Apague o `ui/theme` gerado se ele não for usado.
3. *File → Sync Project with Gradle Files*. Se o Studio sugerir versões mais novas (lint amarelo), pode aceitar.
   Compose 1.12 exige **compileSdk 37 + AGP ≥ 9.1.1** — se o Sync reclamar, atualize o AGP pelo *AGP Upgrade Assistant*.
4. No celular: *Configurações → Sobre o telefone →* toque 7× em **Número da versão** → em *Opções do desenvolvedor*
   ligue **Depuração USB**.
   - Xiaomi/POCO/Redmi (HyperOS/MIUI): ligue também **Instalar via USB** e
     **Depuração USB (configurações de segurança)** — exigem conta Mi logada e chip no aparelho.
5. Conecte o cabo, aceite a chave RSA no celular, escolha o aparelho na barra do Studio e clique **Run ▶**.
   Sem cabo: *Opções do desenvolvedor → Depuração sem fio* → *Pair Devices Using Wi-Fi* no Studio.
6. Logs: no Logcat filtre por `tag:Lensmax`.

As fotos ficam em **Galeria → Pictures/Lensmax** (`LMX_*.jpg`, `LMX_*_AI.jpg`, `LMX_*.dng`).

## Comportamento de hardware

| Recurso | Requisito | Sem suporte |
|---|---|---|
| ISO / shutter manuais | `MANUAL_SENSOR` e nível ≠ LEGACY | Slider de EV (compensação) |
| Foco manual | `MANUAL_SENSOR` e `minFocusDistance > 0` | Só tap-to-focus / AF |
| Balanço de branco | modos AWB do HAL | Chips filtrados pelo que existe |
| RAW/DNG | `OUTPUT_FORMAT_RAW` no CameraX | Chip RAW desabilitado |
| Histograma | Preview+Capture+Analysis na mesma sessão | Rebind sem análise |

Muitos fabricantes só liberam RAW/manual na câmera principal (traseira) e escondem lentes físicas
atrás de uma câmera lógica — isso é limitação do HAL, não do app.
