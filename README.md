# MP495-DirectPrint

Android-приложение: печать фото/PDF на Canon PIXMA MP495 по Wi-Fi напрямую
(Gutenprint → BJNP, TCP 8611), с режимом «только чёрный картридж».

## Сборка
Push в ветку `main` запускает GitHub Actions: собирает `libgutenprint.so` под arm64-v8a,
затем APK. Готовый `app-debug.apk` — в Artifacts запуска.
Если сборка упала — открыть упавший шаг и скопировать последние ~50 строк лога.

## Если печать не идёт
1. Нажать в приложении **«Диагностика драйвера»** — покажет, есть ли MP495 в базе Gutenprint
   и какие значения у PrintingMode / InkType / Resolution / MediaType.
2. Принтер и телефон должны быть в одной Wi-Fi сети, IP принтера — статический/зарезервированный.
