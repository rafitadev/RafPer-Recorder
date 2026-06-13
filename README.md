# RafPer Recorder

Android nativo em Kotlin com pipeline de gravação focado em aparelhos antigos, térmicos limitados e storage lento.

## Gargalos críticos encontrados

- O muxer ainda fazia uma operação por frame com pool bloqueado e `Message` por pacote; em storage lento isso aumenta fila, GC indireto e jitter no callback do encoder.
- A fila antiga reaproveitava buffers, mas dependia de lock no caminho quente (`synchronized(pool)`), exatamente onde o encoder precisa liberar output buffer rápido.
- O fallback de qualidade ainda era otimista demais para J7 Prime/Note7: 854x480/45 FPS pode continuar pesado com jogo aberto e aquecimento.
- Bitrate inicial alto demais aumenta tamanho de pacotes H.264 e pressão no muxer/storage, mesmo quando a prioridade é fluidez e não qualidade.
- Downgrade baseado só em atraso/FPS perde o sinal de storage lento; agora backpressure do muxer também força redução de custo.

## O que mudou para reduzir lag real

- O muxer virou uma fila SPSC fixa: produtor único é o callback do encoder, consumidor único é a thread do muxer. Não há lock por frame.
- O muxer agenda apenas um drain por rajada, não um `Message` por frame, reduzindo eventos no Looper.
- Os buffers de pacotes H.264 são pré-alocados em slots fixos; só crescem em caso raro de pacote maior que o slot.
- Se a fila encher, o encoder não bloqueia: o pacote é descartado, o tuner recebe backpressure e a gravação só retoma no próximo keyframe para evitar stream H.264 quebrado.
- Presets ficaram mais agressivos: aparelhos fracos iniciam em 640x360/40 FPS/~1.1 Mbps, e aparelhos melhores tentam 720p/50 FPS com bitrate menor.
- O auto-tuning reduz primeiro resolução/custo de captura+encode, depois bitrate e FPS, mantendo áudio OFF por padrão.
- O encoder ainda tenta low-latency/vendor hints primeiro, mas cai para `MediaFormat` mínimo se o hardware antigo rejeitar a configuração.

## Decisões de performance

- Captura zero-copy: `MediaProjection` cria um `VirtualDisplay` ligado diretamente ao `Surface` de entrada do `MediaCodec`, sem `Bitmap`, `Canvas` ou `ImageReader`.
- H.264 por hardware sempre que disponível; encoders claramente software são evitados.
- Não existe preview, filtro, efeito, render intermediário ou cópia de frame bruto.
- A única cópia no caminho assíncrono é do pacote H.264 já comprimido para permitir liberar o output buffer do `MediaCodec` sem esperar o storage.
- Foreground service com tipo `mediaProjection` mantém o processo vivo e encerra com limpeza segura para reduzir risco de MP4 corrompido.

## Presets recomendados

| Modo | Resolução | FPS | Bitrate | Keyframe | Áudio |
| --- | --- | ---: | ---: | ---: | --- |
| Ultra leve | 640x360 | 40 | ~1.1 Mbps | 1s | OFF |
| Equilibrado | 960x540 | 45 | ~2.4 Mbps | 1s | OFF |
| Performance | até 1280x720 | 50 | ~3.8 Mbps | 1s | OFF |
| Fallback crítico | 480x270 | 30-40 | 0.65-1.0 Mbps | 1s | OFF |

50 FPS estáveis não são realistas em todo J7 Prime/Note7 com jogo pesado, aquecimento e storage lento. O comportamento correto é preservar responsividade: reduzir resolução, depois bitrate/FPS, e só manter 50 FPS quando o encoder e o storage sustentarem.

## Estrutura

- `MainActivity`: pede permissão de captura e inicia/para o serviço.
- `service/ScreenRecorderService`: foreground service e integração térmica.
- `capture/ScreenRecorderController`: coordena MediaProjection, VirtualDisplay, encoder, muxer e restart de tuning.
- `encoder/SurfaceVideoEncoder`: wrapper H.264 com Surface input e callback assíncrono.
- `muxer/FastMp4Muxer`: fila SPSC de pacotes H.264 e escrita MP4 em thread dedicada.
- `performance/PerformanceAutoTuner`: decisões de fallback por FPS, callback delay, thermal e muxer/storage backlog.
- `settings/RecorderSettings`: presets e MediaFormat otimizado.
