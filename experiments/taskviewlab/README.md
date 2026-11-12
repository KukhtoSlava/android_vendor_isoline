# TaskView lab

Эксперимент к авто-режиму: отдельное приложение держит SurfaceView, SystemUI держит
задачу чужого навигатора (схема этапа 4 плана v1.3 и AAOS). Только для опытов.

**Выключена из сборки** (2026-11-11): форк SystemUI сервер не содержит, клиент в продукт не
ставится. Включить:

```bash
./enable.sh   # сервер -> форк SystemUI (не коммитится)
export ISOLINE_TASKVIEW_LAB=true                   # клиент TaskViewLab -> PRODUCT_PACKAGES_DEBUG
```

Включена ли сейчас: есть ли папка
`frameworks/base/packages/SystemUI/src/com/android/systemui/isoline/taskviewlab/` (тогда
`enable.sh` откажется: «already enabled»). `./enable.sh --disable` убирает сервер из форка (правки, сделанные там, копируются обратно в
`systemui/src/`). Изменения в форке не коммитить: место сервера — здесь.

- Результаты, разбор каждого опыта и требования к car mode:
  [docs/car-mode-taskview.md](../../docs/car-mode-taskview.md)
- Запись в журнале: [шаг 13](../../docs/steps/13-taskview-lab.md)

## Состав

| Часть | Где |
| --- | --- |
| Контракт `isoline-taskviewlab-aidl` | `aidl/` |
| Клиент `TaskViewLab` | `app/` |
| Сервер `TaskViewLabService` | `systemui/src/` (в SystemUI — `com/android/systemui/isoline/taskviewlab/`) |
| Подключение сервера к SystemUI | `systemui/systemui-hooks.patch` (Android.bp, манифест, `SystemUIModule`) |
| Включение / выключение | `enable.sh` |
| Набор регрессии | `test/suite.sh` |

## Управление

```bash
adb shell am start -n org.isoline.taskviewlab/.LabActivity
adb shell am broadcast -a org.isoline.taskviewlab.CMD -p org.isoline.taskviewlab --es cmd <cmd>
adb logcat -s TaskViewLab
```

| Команда | Что делает |
| --- | --- |
| `start:<pkg>[/<activity>][:multi]` | запустить приложение в слоте (`:multi` — `FLAG_ACTIVITY_MULTIPLE_TASK`) |
| `expand`, `collapse`, `toggle` | развернуть / свернуть слот |
| `intercept:on\|off` | в свёрнутом виде касания слота забирает car-экран (тап — развернуть) |
| `trusted:on\|off` | `PRIVATE_FLAG_TRUSTED_OVERLAY` на окне — нужно, чтобы касания доходили до карты |
| `nofocus:on\|off` | `FLAG_NOT_FOCUSABLE` на окне — тап не поднимает задачу car-экрана |
| `autoraise:on\|off` | поднимать карту в `onResume` |
| `reorder:on\|off` | поднять / опустить задачу карты |
| `visible:on\|off` | `setTaskViewVisible` |
| `remove`, `release` | удалить задачу / освободить сессию |
| `orient:land\|rland\|port\|free` | ориентация car-экрана |
| `radius:<px>` | скругление SurfaceView (не проверялось) |
| `anim:fade\|slide` | анимация разворота: затемнение (по умолчанию) или уезжающая панель + снимок |
| `veil:on\|off` | вуаль из снимка при развороте (по умолчанию включена); панель анимируется всегда |
| `dump` | состояние сессии на сервере |
| `refill:on\|off` | автозапуск приложения в пустой слот (для тестов) |
| `unbind`, `bind` | отвязаться от сервиса без закрытия сессии / привязаться снова (проверка `onDestroy` сервиса) |

Кнопка «Apps…» — выбрать любое установленное приложение для слота; выбор запоминается и
запускается сам при следующем открытии. Запуск встроенного приложения из лаунчера поднимает
лабораторию и разворачивает слот. Если задачу слота смахнули в recents, приложение, открытое из
лаунчера, снова попадает в слот, а при возврате в лабораторию с пустым слотом оно
запускается заново (документ, 4.26).

Рабочая конфигурация (`trusted:on`, `nofocus:on`, `autoraise:on`) включена по умолчанию.
Выключать её — только чтобы воспроизвести проблемы 1–3 из документа.

`start` другого пакета заменяет текущую задачу (старая удаляется, новая запускается в
свежем TaskView). Сервер сверяет границы задачи с запрошенными и доприменяет их после
переходов (документ, 4.21).

Набор регрессии на телефоне (лаборатория включена и установлена): `test/suite.sh` —
печатает PASS/FAIL по каждому сценарию (документ, 5.7).

Тестовые средства (для `test/suite.sh`):

- `adb shell setprop debug.isoline.tvlab.release_poll_ms <мс>` — как часто сервер перепроверяет
  выводимый из работы TaskView с запуском в пути (по умолчанию 250);
- `adb shell setprop debug.isoline.tvlab.adopt_delay_ms <мс>` — задержка перед переносом
  задачи (окно для проверки отмены переноса), по умолчанию 0;
- команда `refill:off|on` — не запускать приложение в пустой слот автоматически.

Ограничения: одна сессия на весь SystemUI; `TaskViewTransitions` берётся отражением.
