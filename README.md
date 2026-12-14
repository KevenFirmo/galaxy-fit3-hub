# Galaxy Fit3 Hub — Live Map, Split QWERTY Keyboard & Custom Apps

Ecossistema completo de código aberto para o **Samsung Galaxy Fit3 (SM-R390, firmware `R390XXU0AZA3`)**, construído sobre o [yksen/fit3-toolkit](https://github.com/yksen/fit3-toolkit).

Combina um **app Android companheiro (`Fit3 Hub`)**, **apps nativos em C + LVGL 8.3 (`.f3x`)** e um **teclado de resposta nativo aprimorado** com **QWERTY Dividido animado (`Q2`)**, **Swipe PT-BR**, **T9** e **Desenho de Letras**.

---

## Principais Recursos

### 1. Live Map & Navegação Turn-by-Turn (`android/` + `watch/apps/map.c`)
- **Mapa em tempo real na pulseira (256 × 296 px, 16 cores AMOLED)** transmitido via Bluetooth RFCOMM (canal 29) em blocos únicos `.f3m` com verificação CRC32.
- **Integração com Google Maps e Waze:** lê automaticamente notificações de navegação, exibe seta de curva, distância, nome da rua, barra de progresso de proximidade e vibração háptica antes da curva.
- **Rota azul OSRM + tiles Esri/OpenStreetMap (com suporte opcional a Mapbox):** download paralelo em 4 threads, cache em RAM + disco e tabela LUT RGB555 para codificação rápida (~2 ms/frame).
- **GPS contínuo com tela bloqueada:** Foreground Service `location|connectedDevice`, `PARTIAL_WAKE_LOCK` e fusão de provedores (`GPS`, `FUSED`, `PASSIVE`, `NETWORK`).
- **3 temas visuais** (AMOLED Dark, Sol Forte, Minimal), auto-zoom por velocidade, modo eco e alerta de velocidade.

### 2. Teclado de Resposta Nativo com 4 Modos (`watch/keyboard/kbd.c`)
Injetado diretamente na página de respostas rápidas das notificações da pulseira (**Responder**), com 4 modos alternáveis pelo botão superior esquerdo:

| Modo | Descrição |
|---|---|
| **`Q2` (Padrão)** | **QWERTY Dividido** em 2 metades (`Q–T` e `Y–P` com `Ç`) com **teclas grandes de 48 × 50 px**, transição deslizante animada a 60 FPS (acompanha o dedo ao arrastar ou via botão `Y-P >>` / `<< Q-T`) e **autocompletar PT-BR em tempo real** |
| **`QWE`** | QWERTY completo com toque normal **e digitação por Swipe (arrastar o dedo)** com 3 sugestões de palavras |
| **`T9`** | Teclado numérico 3 × 4 clássico |
| **`DES`** | Área de desenho de letras (unistroke) com atalhos de gesto (esquerda = apagar, direita = espaço) |

### 3. Apps Extras, Application Hub & Watchfaces Nativas (`watch/` + `docs/`)
- **`watch/hub.c` — Application Hub (Grade 2 colunas + Lista):** interface renovada estilo watchOS com modo grade em 2 colunas (alternável para lista), reordenação e textos em PT-BR.
- **`todo.c` — Lista de Tarefas (To-Do):** sincronização de checklist com horários direto do celular (`/user/todo.dat`).
- **`watchface.c` & `NativeWatchfaceBuilder.kt` — Watchfaces Customizáveis:** editor visual na UI WebView do app Android com suporte a watchface `.f3x` e geração/instalação de watchfaces nativas (`LQ_WF`) documentadas em `docs/watchface_format.md`.

---

## Estrutura do Repositório

```text
galaxy-fit3-hub/
├── android/                  # App Android companheiro (Kotlin / WebView UI / Gradle)
│   └── app/src/main/
│       ├── assets/ui/index.html        # Interface moderna WebView (Mapa, To-Do, Watchface & Ajustes)
│       └── java/com/fit3/livemap/
│           ├── MainActivity.kt             # Bridge WebView + controles nativos
│           ├── MapSyncService.kt           # Serviço GPS + Bluetooth em 2º plano
│           ├── OsmTileRenderer.kt          # Renderização de tiles Esri/OSM/Mapbox + rota azul + HUD
│           ├── F3mEncoder.kt               # Codificador .f3m 4-bit com LUT RGB555
│           ├── Fit3RfcommClient.kt         # Cliente Bluetooth RFCOMM persistente (ch 29)
│           ├── NavNotificationListener.kt  # Leitor de notificações Google Maps / Waze
│           ├── OsrmRouter.kt               # Roteamento OSRM + geocodificação Nominatim
│           ├── NativeWatchfaceBuilder.kt   # Gerador de watchfaces nativas LQ_WF
│           └── TodoSync.kt / WatchfaceSync.kt / F3xInstaller.kt
├── watch/
│   ├── hub.c                 # Application Hub (Grade 2 colunas estilo watchOS + Lista)
│   ├── apps/
│   │   ├── map.c             # App nativo Live Map (.f3x)
│   │   ├── todo.c            # App nativo To-Do (.f3x)
│   │   └── watchface.c       # Watchface customizada (.f3x)
│   └── keyboard/
│       ├── kbd.c             # Teclado de resposta (Q2 animado, QWE+Swipe, T9, DES)
│       └── hw_tpl.h          # Templates de reconhecimento de desenho
├── docs/
│   └── watchface_format.md   # Especificação do formato nativo de watchfaces (LQ_WF)
├── tools/
│   ├── build_pt_dict.py      # Gera /user/pt_dict.bin (dicionário PT-BR para Swipe/Autocomplete)
│   ├── fit3_map_sender.py    # Envio de frames .f3m de teste pelo PC
│   ├── fit3_todo_sync.py     # Sincronização de To-Do pelo PC
│   ├── fit3_wf_editor.py     # Inspetor/editor CLI de watchfaces nativas LQ_WF
│   └── *_icon.png            # Ícones 64×64 dos apps .f3x
```

---

## Como Compilar e Usar

### Pré-requisitos
- Clone do [yksen/fit3-toolkit](https://github.com/yksen/fit3-toolkit) com seu próprio firmware stock `R390XXU0AZA3` (nenhum binário da Samsung é distribuído neste repositório).
- Toolchain `arm-none-eabi-gcc` e Python 3 (para compilar os `.f3x` e o pacote do teclado).
- Android SDK 34 + JDK 17 + Gradle 8.7 (para compilar o app Android).

### 1. Compilar o App Android (`Fit3 Hub`)
```bash
cd android
gradle assembleDebug
# APK gerado em: android/app/build/outputs/apk/debug/app-debug.apk
```
No celular:
1. Informe o endereço MAC Bluetooth da sua Galaxy Fit3 (`AA:BB:CC:DD:EE:FF`).
2. Conceda as permissões de **Bluetooth**, **Localização (Permitir o tempo todo)**, **Leitura de Notificações** e **Ignorar Otimização de Bateria**.
3. Feche o app oficial *Samsung Galaxy Wearable* durante o uso do Live Map (o canal RFCOMM 29 aceita uma sessão por vez).

### 2. Compilar os Apps `.f3x` da Pulseira
Copie `watch/apps/*.c` e `tools/*_icon.png` para dentro do seu `fit3-toolkit` e compile:
```bash
python src/f3x/build_f3x.py src/watch/apps/map.c local/f3x/fit3-map.f3x --name "Live Map" --icon tools/map_icon.png
python src/device/f3x_install.py --addr AA:BB:CC:DD:EE:FF install local/f3x/fit3-map.f3x
```

### 3. Compilar o Firmware com Teclado `Q2` + Dicionário PT-BR
Copie `watch/keyboard/kbd.c` e `watch/keyboard/hw_tpl.h` para `fit3-toolkit/src/watch/`, gere o dicionário PT-BR e compile o pacote:
```bash
python tools/build_pt_dict.py
python src/build_firmware.py local/firmware/stock-aza3.bin local/firmware/hub-kbd-q2.bin \
  --reply-keyboard --kb-lang pt,en --kb-font /caminho/para/fonte.ttf --tile
```
Envie `pt_dict.bin` para `/user/pt_dict.bin` na pulseira e faça o flash com `src/device/f3_flash.py`.

---

## Aviso Legal e Créditos

- Baseado no excelente trabalho de engenharia reversa e SDK do **[yksen/fit3-toolkit](https://github.com/yksen/fit3-toolkit)** (Apache-2.0).
- Este repositório contém **apenas código próprio e modificações open-source** — nenhum firmware, fonte proprietária ou dado pessoal é incluído.
- Use por sua conta e risco; mantenha sempre uma cópia do firmware stock `R390XXU0AZA3`.
