# 变更说明

## 基本信息

| 项目 | 内容 |
| --- | --- |
| 提交 | `3c4367e4f2da5cd64c577c48960e518de44f1dc1`（分支 `main`，已推送） |
| 基线 | `49402c8` |
| 日期 | 2026-12-03 |
| 范围 | 22 个文件（12 修改 + 10 新增），+2535 / −249 行 |
| 触发 | 全量代码审查 `ce-code-review`，run `20261203-145605-0cdfba3e`。6 个视角 + 独立验证门，17 条原始发现收敛为 4 条 P1，结论 `Ready with fixes` |

本次改动只涉及可靠性、状态一致性与回归测试，不改变产品的计时/响铃交互设计。另将此前未纳入版本控制的 `NapUi.kt`（UI 主题色与组件符号）一并提交，漏加会直接编译失败；`NapMath.kt` 提取 `MIN_MINUTES` / `MAX_MINUTES` / `DEFAULT_MINUTES` / `SPAN_MINUTES` 常量，`clampMinutes` 改用常量实现。

---

## 一、P1 修复（4 项）

### 1. start 回滚丢弃写失败状态 — `NapAlarm.kt`

- **原问题**：`rollbackStart` 调用了 `finishSafely` 但丢弃其 `Boolean?` 返回值。磁盘仍停留在 `PENDING` 时，代码照常取消闹钟并只提示「设置失败」，导致闹钟与磁盘状态不一致。
- **改法**：明确 `finishSafely` 三态契约 —— `true` 落盘成功 / `false` 旧 id 或已空闲 / `null` 重试后仍写不进磁盘。start 的四个失败分支统一走 `rollbackStart`；先消费返回值，`null` 时**保留闹钟**、发可见通知「午睡状态未能保存，请重新打开应用」，并返回专用 `Problem`。

### 2. 开机读失败静默丢午睡 — `NapAlarm.kt`

- **原问题**：`recoverAfterBoot()` 读状态抛 `IOException` 时直接 `return`，午睡会话静默丢失。
- **改法**：不再静默返回，发 `nap_info` 通知「无法读取午睡状态，请重新打开应用以恢复闹钟」。

### 3. 假 IDLE 污染控制流 — `NapStore.kt`

- **原问题**：`state` 用 `.catch { emit(emptyPreferences()) }` 把读失败伪装成 IDLE，上层无法区分「确实没有午睡」和「读不出来」。
- **改法**：
  - `state` 改为 `Flow<NapStateLoad>`，区分 `Loaded` / `Unavailable`，用 `retryWhen` 每 2 秒重订阅；
  - 删除宽松读，只保留唯一严格读 `current()`（失败抛 `IOException`）；
  - `MainActivity` 删掉宽泛预检查，直接 `recoverSession()`，读失败显示错误页；
  - `NapRingingActivity` 读失败时保留关闭入口，非 RINGING 会话按设计自行 finish。

### 4. 停止未落盘仍遗留通知/亮屏锁 — `NapAlarm.kt`

- **原问题**：`stopLocked` 的 `null` 分支只返回失败，未清理响铃通知与亮屏锁。
- **改法**：抽出 `cleanupTransient()`（亮屏锁 + 响铃/会话通知 + 音频服务）和 `cleanupSession()`；按 `finishSafely` 三态分别处理。`null` 分支清理瞬时资源但**保留闹钟**（磁盘未落盘，闹钟仍会到点响铃），并提示「停止未能保存，闹钟仍会按时响铃，请重试停止」。

---

## 二、残余风险修复（4 项）

| 风险 | 改动 | 关键文件 |
| --- | --- | --- |
| 状态文件损坏被静默清空 | `corruptionHandler` 由 `emptyPreferences()` 改为 `preferencesOf(STATE_CORRUPTED to true)`；新增 `NapState.corrupted` 与 `claimAfterCorruption(id)`，`claimAlarm` 返回 false 时认出「状态丢失而非陈旧事件」，重建 RINGING 会话走正常响铃链路；`prepare()` 消费标记；`recoverSession` / `recoverAfterBoot` 对 IDLE + corrupted 给可见提示 | `NapStore.kt`、`NapAlarm.kt` |
| `BOOT_COUNT = -1` 退化 | **算法刻意不改**：用墙钟反推重启会破坏「修改系统时间不跳变」的设计契约。只在 `pendingTarget` 注释写清退化边界，并加回归测试钉住行为 | `NapAlarm.kt`、`NapAlarmTest.kt` |
| 导出组件可被外部 Intent 误触 | `MainActivity.onNewIntent` 加 `naptimer://open/...` 来源白名单；同步给 `NapAudioService.notifyMissed` 的回跳 PendingIntent 补 `.setData(Uri.parse("naptimer://open/missed"))`，否则该提示会被白名单拦掉 | `MainActivity.kt`、`NapAudioService.kt` |
| `START_REDELIVER_INTENT` 与 `startId` 组合 | 三处 `stopSelf(startId)` 改为无参 `stopSelf()`，`startId` 形参改名 `_startId`；保留 `START_REDELIVER_INTENT` 与 `generation`，消除旧 startId 被新请求取代的影响 | `NapAudioService.kt` |

---

## 三、测试变更

### JVM / Robolectric 层

- 新增 `NapStoreReadFaultTest.kt`、`NapStoreWriteFaultTest.kt`、`MainActivityTest.kt`、`TestReset.kt`；改写 `NapAlarmTest.kt`、`NapAudioServiceTest.kt`、`NapStoreTest.kt`、`TargetSdkBehaviorTest.kt`。
- 覆盖：start 回滚写失败、开机读失败、RINGING 下 stop 写失败、读失败可区分、UI 读失败后可重试不冻结、损坏文件仍响铃、重开/开机提示、`BOOT_COUNT` 不可用、被取代 startId 竞态、`notifyMissed` 来源、音频重配 guard 四条件各自失效、正常与兜底通知渠道成对对照、Activity 来源白名单。
- 为表达「第一次写失败、第二次成功」，在 `NapStore` 加测试可见的一次性钩子 `transientFinishFailures`（`internal AtomicInteger`）：生产恒为 0，注入时 `finish()` 抛真实 `IOException`，重试仍走真实 DataStore 落盘，不用 mock 替换状态机。

### 设备侧（instrumentation）

- 新增 `app/src/androidTest/` 下 `AndroidManifest.xml`、`DeviceSupport.kt`、`NapLockScreenDeviceTest.kt`、`NapBootRecoveryDeviceTest.kt`，以及 `scripts/verify-device-scenarios.sh`。
- `app/build.gradle.kts` 补 `testInstrumentationRunner` 与 3 个 `androidTestImplementation`，使设备侧测试可编译运行。
- 锁屏用例：真实亮屏、锁屏兜底通知（`VISIBILITY_PUBLIC` + 停止动作 + 系统闹铃音 + full-screen intent）、响铃界面 `RESUMED` 且 `KEEP_SCREEN_ON`、陈旧会话自行结束。
- 重启用例：`REBOOT` / `PACKAGE_UPDATED` 恢复链路，以及 `armBeforeReboot` / `verifyAfterReboot` 两阶段跨真重启验证；缺 stage 参数时 `assumeTrue` 跳过，不影响常规测试轮次。

---

## 四、验证记录

| 项目 | 命令 | 结果 |
| --- | --- | --- |
| JVM 全量回归 | `./gradlew :app:testDebugUnitTest --offline` | **183 tests / 0 failures / 0 errors / 0 skipped** |
| 调试包构建 | `./gradlew :app:assembleDebug --offline` | BUILD SUCCESSFUL |
| 设备侧 + 真重启 | `./scripts/verify-device-scenarios.sh --all --yes` | 设备侧 `OK (8 tests)`；真重启后 `OK (1 test)` |
| 真重启实测数据 | 同上 | uptime `317 → 64`、`BOOT_COUNT 27 → 28`、`alarm_lines 13 → 3`、`verifyRemainingMillis=161443` |
| 脚本语法 | `bash -n scripts/verify-device-scenarios.sh` | 通过 |
| 稳定性 | 设备侧连续 3 次回归 | 全绿 |

---

## 五、边界与实测坑点

- `sys.boot_completed=1` 只表示开机广播**开始**，不代表接收器跑完。实测设备有 112 个接收器、`completeLatency≈60s`，因此脚本轮询 `dumpsys alarm` 等待恢复落地，固定 sleep 8s 会误报；等待期间不能跑 `am instrument`，否则 force-stop 会掐掉待处理广播。
- 恢复时间 `endWall = currentTimeMillis + remainingMillis(elapsedRealtime)` 存在 ≤1ms 采样抖动，断言用 **1s 容差**，不用 `assertEquals`。
- 设备侧 `getActiveNotifications()` 在 instrumentation 进程返回空，改用 `dumpsys notification --noredact` 黑盒断言并轮询等待异步投递；通知操作须用 `targetContext`，用测试 APK 自己的 Context 会 `SecurityException`。
- `setShowWhenLocked` / `setTurnScreenOn` 在 API 27+ 走 Activity token，不出现在 `window.attributes.flags`，改以 `aapt dump xmltree` 做静态 Manifest 校验。
- 模拟器 `/data` 低存储保护会导致安装主 APK 失败，脚本会调低 `sys_storage_threshold_*`；设备上的主 APK 必须与源码一致，否则链接到旧 dex 会 `NoSuchMethodError: prepare$default`。
- Gradle `--offline` 不认缓存里的 androidx.test 依赖，需先用带 TLSv1.2 + 当前代理参数的 Gradle 联网解析一次，之后可离线。
- Robolectric 下 `MainActivity` 测试曾因 `tearDown` 的 `resetNapTestState → NapAlarm.stop` 与 `onNewIntent` 的 `lifecycleScope` 协程互抢 `sessionMutex` 死锁；解法是等恢复副作用落地、idle 主 Looper 后自行 stop 再 destroy。
- 设备重启脚本默认**不重启**；真正跨重启必须显式 `--reboot`，且在执行 `adb reboot` 前停住等待输入 `YES`（CI 用 `--yes`）。

---

## 六、文件清单

**主源码（9）**

- `app/build.gradle.kts`（M）
- `app/src/main/AndroidManifest.xml`（M）
- `app/src/main/java/com/naptimer/MainActivity.kt`（M）
- `app/src/main/java/com/naptimer/NapAlarm.kt`（M）
- `app/src/main/java/com/naptimer/NapAudioService.kt`（M）
- `app/src/main/java/com/naptimer/NapMath.kt`（M，提取分钟常量）
- `app/src/main/java/com/naptimer/NapRingingActivity.kt`（M）
- `app/src/main/java/com/naptimer/NapStore.kt`（M）
- `app/src/main/java/com/naptimer/NapUi.kt`（A，补齐既有代码引用的 UI 符号）

**JVM 测试（8）**

- `app/src/test/java/com/naptimer/MainActivityTest.kt`（A）
- `app/src/test/java/com/naptimer/NapStoreReadFaultTest.kt`（A）
- `app/src/test/java/com/naptimer/NapStoreWriteFaultTest.kt`（A）
- `app/src/test/java/com/naptimer/TestReset.kt`（A）
- `app/src/test/java/com/naptimer/NapAlarmTest.kt`（M）
- `app/src/test/java/com/naptimer/NapAudioServiceTest.kt`（M）
- `app/src/test/java/com/naptimer/NapStoreTest.kt`（M）
- `app/src/test/java/com/naptimer/TargetSdkBehaviorTest.kt`（M）

**设备侧与脚本（5）**

- `app/src/androidTest/AndroidManifest.xml`（A）
- `app/src/androidTest/java/com/naptimer/DeviceSupport.kt`（A）
- `app/src/androidTest/java/com/naptimer/NapBootRecoveryDeviceTest.kt`（A）
- `app/src/androidTest/java/com/naptimer/NapLockScreenDeviceTest.kt`（A）
- `scripts/verify-device-scenarios.sh`（A）

---

## 七、未覆盖与后续

- 本次设备验证在 Android 模拟器 `Pixel_9_Pro_XL_3`（API 36）上完成；设计文档明确**模拟器不能代替真机验证**，物理真机需人工执行同一脚本：
  `ANDROID_SERIAL=<真机序列号> ./scripts/verify-device-scenarios.sh --all`
- 仍需人工确认：PIN 安全锁屏下息屏到点全屏越 Keyguard、拒绝通知/精确闹钟/全屏 Intent 权限后的兜底、Doze 与省电模式、国产 ROM 自启动与电池优化白名单、多 Android 版本（minSdk 26）与厂商机型。

回滚方式：该提交已推送到 `origin/main`，如需撤销使用 `git revert 3c4367e`；回滚属外部写操作，执行前需另行确认。
