# Apple AirPods Smart Routing 规则分析（macOS / iOS）

> 本文档基于本地 macOS 系统二进制 `/System/Library/CoreServices/audioaccessoryd` 的反编译分析，以及 `/System/Library/PrivateFrameworks/MediaExperience.framework/Versions/A/Resources/InterruptionPriorityForTipi.plist` 的配置解析整理而成。
>
> 说明：iOS 模拟器运行时（iOS 27.2）不包含蓝牙硬件守护进程 `audioaccessoryd`，但 macOS 的 `audioaccessoryd` 与 iOS 共用同一套 Darwin 源码，内部通过 `GestaltGetDeviceClass()`、`MGIsDeviceOfType()`、`MGGetBoolAnswer("ExclaveCapability")` 区分 macOS 与 iOS（iPhone/iPad/Watch）分支。

---

## 1. 核心架构与参与方

Apple 的 AirPods 自动切换（Smart Routing / TiPi）由三层协同完成：

1. **音频会话 / 媒体层（`MediaExperience` / `AudioSession` / `MediaRemote`）**
   - 当本机应用准备播放音频时，向 `audioaccessoryd` 发送 `BTAudioRoutingRequest`，携带 `audioScore`、`appBundleID`、`clientID`、`flags` 等信息。
   - 音频类别到分数的映射由 `InterruptionPriorityForTipi.plist` 定义，由 `-[BTSmartRoutingDaemon _smartRoutingAudioArbitrationConvertToMXScore:withMode:]` 加载。
2. **Smart Routing 仲裁守护进程（`audioaccessoryd`）**
   - 核心类：`BTSmartRoutingDaemon`、`SRArbitrationManager`、`SRContextualStateManagement`、`SRConnectionManager`、`SRLEPipe`。
   - 负责设备选举（TiPi Election）、Hijack 仲裁（V1 / V2 / V3）、Relay Conduit 跨设备消息同步、横幅提示（`MOVED_TO` / `CONNECTED`）及所有权控制。
3. **蓝牙栈与耳机固件（`bluetoothd` / AACP）**
   - 通过 AACP 维护 TiPi 表、连接所有权（`OwnsConnection`）、`AudioSource` 状态以及耳机当前音频流状态（`audioStreamState`：`Unknown=0`、`Idle=1`、`A2DP=2`、`SCO=3`）。

---

## 2. 音频类别与优先级分数（`audioScore` / `MXScore`）

根据 `InterruptionPriorityForTipi.plist`，Apple 将 `AudioCategory` 与 `AudioMode` / `InterruptionStyle` 映射为整型优先级分数：

### 2.1 `AudioCategoryMap` -> `InterruptionPriorityMap` 映射

| `AudioCategory` | 映射组 | 分数 (`Priority`) | 说明 |
| :--- | :--- | :--- | :--- |
| `SystemSoundsAndHaptics`、`VoiceOver`、`WaterEjection`、`FindMyPhone`、`PlayAndRecord`、`Record` | `PlayAndRecordNoBluetooth` | **`100`** | 系统提示音、触感音效、无蓝牙录音等 |
| `EmergencyAlert`（`AudioMode = Beacon`） | `EmergencyAlert` | **`100`** | 信标类紧急提示 |
| `AmbientSound`、`AudioProcessing`、`Notice` | `AmbientSound` | **`201`** | 环境音、通知提示音（Notice） |
| `MediaPlayback`、`MediaPlaybackNoSpeaker`、`Audio/Video`、`FindMyAudioDevice`（`Mixable`） | `MediaPlayback` | **`201`** | 可混音的媒体播放（如网页短音效、后台混音） |
| `SoloAmbientSound` | `SoloAmbientSound` | **`300`** | 独占环境音 |
| `MediaPlayback`、`MediaPlaybackNoSpeaker`、`Audio/Video`、`FindMyAudioDevice`（`NonMixable`） | `MediaPlayback` | **`301`** | 常规音乐/视频等独占媒体播放 |
| `Alarm`、`Alert`、`LiveAudio`、`Multi`、`Record_WithBluetooth`、`RingtonePreview`、`Voicemail`、`VoicemailGreeting` | `LiveAudio` | **`301`** | 闹钟、警报、语音信箱、蓝牙录音 |
| `PlayAndRecord_WithBluetooth`（`Default`、`SpokenAudio`、`VideoRecording`、`SpeechRecognition`、`Measurement`、`Raw`、`GameChat`、`MoviePlayback`、`VoicePrompt`、`VoiceMessages`、`FindMyPhone`） | `PlayAndRecord_WithBluetooth` | **`301`** | 蓝牙双向音频常规模式 |
| `EmergencyAlert` / `EmergencyAlert_Muteable`（`Mixable`） | `EmergencyAlert` | **`301`** | 可混音紧急警报 |
| `Ringtone` | `Ringtone` | **`401`** | 来电铃声 |
| `PhoneCall`、`TTYCall` | `PhoneCall` | **`501`** | 电话 / TTY 通话 |
| `PlayAndRecord_WithBluetooth`（`VoiceChat`、`VideoChat`、`RemoteVoiceChat`、`Ibis`） | `PlayAndRecord_WithBluetooth` | **`501`** | 语音/视频通话（VoIP / FaceTime 等） |
| `HearingTest` | `HearingTest` | **`501`** | 听力测试 |
| `EmergencyAlert` / `EmergencyAlert_Muteable`（`NonMixable`） | `EmergencyAlert` | **`601`** | 不可混音紧急警报 |

此外，`audioaccessoryd` 内部还存在两个特殊硬编码分数：
- **`121`**：应用主动 Opt-out Smart Routing（在请求阶段记录 `"Opt-out SR for app %@"` 并拒绝路由，`action = 3`）。
- **`801`**：最高优先级系统事件（在 `allowBTHijackWithAudioScore:` 中与 `121`、`501` 一同被视为 `SCO` 状态下的特殊远端类别）。

---

## 3. 发起劫持（Hijack）的完整决策链

当本机收到 `BTAudioRoutingRequest` 时，进入 `-[BTSmartRoutingDaemon _smartRoutingAudioRoutingRequest:withResponseHandler:]`：

### 3.1 前置过滤条件（任一命中即跳过劫持，返回 `DontRoute` / `HijackBackOff`）

1. **手动切回冷却**：距离上次手动切回扬声器（`manualRouteSpeakerTicks`）`<= 479` 秒（即 `< 480s`），跳过（`"Too soon since last manual route"`）。
2. **分数过低**：`audioScore <= 99`，直接跳过（`"Audio score less than 100"`）。
3. **锁屏状态**：`_effectiveScreenLocked == true`，跳过（`"Screen locked"`）。
4. **Watch 对端闹钟豁免**：如果对端是 Apple Watch（`otherTipiDeviceIsWatch`）且本机请求类别为 `"Alarm"`，跳过。
5. **上一轮劫持未完成**：`routingAction == 1 && !routed && lastResponse < 0.3s`，跳过（`"Previous hijack hasn't finished"`）。
6. **Opt-out 分数**：`audioScore == 121`，跳过，并在未路由时启动扬声器回落计时器。
7. **对端刚手动路由**：对端手动路由时间（`otherTipiManuallyRouteTicks`）`<= 9` 秒且当前 `audioRoute == 1`，跳过。
8. **已在本机路由**：`routed != 0`，直接返回 `action = 1`（`Route`）。
9. **HFP 建立失败冷却**：距离上次 `hfpSetupFailTicks <= 4` 秒，跳过。
10. **Fake Hijack 标记**：`flags & 2` 且无 `hijackBackoffTicks`，仅在条件满足时跳过实际路由（`"Fake hijack should not route"`）。
11. **入耳检测**：`!_inEarConnectedCheck:`，跳过（`"Buds out of ear"`）。
12. **Hijack 冷却窗口**：存在有效 `hijackBackoffTicks`，返回 `action = 4`（`HijackBackOff`）。

### 3.2 三层劫持仲裁（V3 -> V2 -> V1）

通过前置过滤且耳机支持 Hijack V2 后，按以下顺序仲裁：

#### 第一层：Hijack V3 上下文仲裁（`SRContextualFallbackHijack`）

触发条件：
- Feature flag `AudioAccessoryFeatures/SRContextualFallbackHijack` 开启；
- **本机分数与对端分数相等**（`audioScore == otherTipiAudioCategory`）；
- **分数区间在 `[200, 301]`**（覆盖环境音、混音媒体、常规媒体播放等）。

仲裁逻辑：
1. **macOS 活跃度检查**：若 `SRSourceDevice.isUserActive == false`，直接拒绝（`"User not active on Mac"`）。
2. **上下文状态评估**（`-[SRContextualStateManagement evaluateContextualHijackForWxDevice:...]`）：
   - 存在未过期的缓存结果时直接复用缓存。
   - 否则调用 `-[SRContextualStateManagement _computeContextualState]`：
     - **iOS（`DeviceClass == 1` 且支持 `ExclaveCapability`）**：支持注视/注意力检测（`performAttentionCheckForWxDevice:`），用于判断用户当前是否正在看该 iPhone。
     - **macOS（无 `ExclaveCapability` 或 `DeviceClass != 1`）**：`_computeContextualState` 直接返回 `1`（`Contextual state allows hijack`，允许劫持）。

#### 第二层：Hijack V2 分数仲裁（`-[SRArbitrationManager allowBTHijackWithAudioScore:srWxDevice:context:hijackDeniedReason:]`）

当不满足 V3 触发条件时，调用 `allowBTHijackWithAudioScore:`：

1. **硬门槛**：`localScore <= 199`（`<= 0xC7`）**直接拒绝**，且 `hijackDeniedReason` 为 `nil`（**不会**回退到 V1）。因此 `SystemSoundsAndHaptics`（`100`）在 V2 中被彻底拦截。
2. **远端无分数回退**：若对端从未上报分数（`otherTipiAudioCategory == 0`），返回 `NO` 并附带原因 **`"Fall back to legacy hijack"`**，交给下方的 **V1** 处理。
3. **401 铃声特殊规则**：若 `localScore == 401`，仅当 `otherTipiDeviceIsWatch != 0` 且 `otherTipiAudioCategory < 401` 时允许；对非 Watch 对端一律拒绝。
4. **核心比较规则**：**`localScore >= otherTipiAudioCategory`** 才允许劫持。
5. **501 通话歧义规则**：若 `localScore == 501 && otherTipiAudioCategory == 501`，默认以 `"Ambiguity"` 拒绝；仅当满足 `isPhoneCallHijack`（本机为 iPhone `DeviceClass == 1`、`prioritizedCallEnabled`、`activeCallCount > 0`、对端蓝牙名为 `"Mac"` 且系统主版本 `> 14`）时允许抢占。
6. **蓝牙流状态过滤（`wxStreamState`）**：
   - `Idle (1)` / `Unknown (0)`：按上述分数比较放行。
   - `A2DP (2)`：只要 `otherTipiAudioCategory != 501`（对端不是通话），就按分数比较放行；若对端为 `501`，回退到 Legacy Hijack。
   - `SCO (3)`：仅当 `otherTipiAudioCategory` 为 `121`、`501`、`801` 或本机有 `incomingCallRingtone` 时放行，否则回退到 Legacy Hijack。

#### 第三层：Hijack V1 Legacy（`LABEL_139`）

当耳机固件不支持 V2，或 `allowBTHijackWithAudioScore:` 返回 `"Fall back to legacy hijack"`（典型情况：**对端 `otherTipiAudioCategory == 0`**）时进入 V1：

- 检查耳机当前 `audioStreamState`：
  - 若 `audioStreamState <= 1`（`Unknown` 或 `Idle`），且满足时间间隔条件（距离上次请求 `> 5s`）且非 `"Mac"` 特殊豁免 / 5s 内铃声恢复场景：直接通过 `_setOwnershipViaBTHAL:1` 抢占所有权，并发送 `audioRoutingSetOwnershipToFalse = true`（`reason = "LegacyHijack"`）。
  - 否则通过 Relay Conduit 向对端发送 `audioRoutingHijackRequest = true` + `audioRoutingScore` 请求仲裁。

---

## 4. 被动接收劫持请求（对端抢占本机）

当本机收到来自对端的 Relay Conduit 劫持请求时，由 `-[BTSmartRoutingDaemon _mediaRouteHijackWithAudioScore:wxAddress:andAudioResponseID:]` 处理：

1. 检查 `_checkHijackBackoffTickForRequestFromDeviceWithAddress:andAudioResponseID:`，若处于退避期则忽略或拒绝。
2. 将对端发来的 `audioScore` 与本机 `_localDeviceAudioCategory` 比较：
   - `remoteScore >= localScore`：允许劫持（`501 == 501` 除外，返回 `"AmbiguousPriority"`）。
   - `remoteScore < localScore`：拒绝劫持（`"LowerPriority"`）。
3. 进入 `-[BTSmartRoutingDaemon _mediaRouteHijackResponse:wxAddress:andAudioResponseID:andAllowedToHijack:withReason:]`：
   - **若允许劫持**：
     - 调用 `_setOwnershipViaBTHAL:withOwnership:0` 放弃蓝牙所有权；
     - 调用 `_sendNowPlayingCommand:1` 暂停本地媒体播放；
     - 回复 `audioRoutingHijackAnswer = 1`；
     - 若当前处于本机路由状态，启动 2.0 秒后切回扬声器的计时器（`_startRouteToSpeakerTimer:...` `"Hijacked Away"`）；
     - 若当前活跃度/通话满足条件，弹出 `"MOVED_TO"` 横幅（超时 20 秒，提供 `ReverseRoute` 切回按钮）。
   - **若拒绝劫持**：
     - `LowerPriority` 回复 `audioRoutingHijackAnswer = 3`；
     - `AmbiguousPriority` 回复 `audioRoutingHijackAnswer = 2`。

---

## 5. macOS 端的额外切换触发路径

除了 `BTAudioRoutingRequest` 驱动的正常劫持外，macOS 还有两条常见触发路径：

1. **蓝牙音频激活（`-[BTSmartRoutingDaemon _bluetoothAudioOnQueue:]`）**
   - 监听 `A2DP_ACTIVITY_STATE` 与 `SCO_ACTIVITY_STATE` 通知。
   - A2DP 激活时，会在内部 `audioSessionMap` 中为虚拟客户端（`0x1FFFFFFFF`）写入分数 **`301`**，并将 `_activityLevelA2DP` 与 `_activityLevelMediaPlaying` 置为 `true`。
   - 当关闭自动切换（`!_prefSmartRoutingMacAutomaticSwitching`）且满足条件时，也会主动接管并更新路由状态。
   - A2DP/SCO 停止后，清除该条目并调用 `_sendAudioCategoryToAllTipiDevices` 通知所有 TiPi 对端当前分数变化。

2. **Mac 解锁 / 主动接管（`_macScreenUnlockPowerEvent` & `_proactivelyTakeOwnershipOfDevice:`）**
   - 屏幕解锁时若 `_localDeviceAudioCategory <= 300`，会展示连接横幅。
   - 在 `_proactivelyTakeOwnershipOfDevice:` 中，若本机尚未拥有所有权、对端 `otherTipiAudioCategory < 101`（即 `<= 100`，处于空闲或仅系统音状态），且附近 RSSI 满足阈值（`audioStreamState == 1` 时 `rssi >= -69`，或 `audioStreamState == 0` 且无音频流且 `nearbyRssi > -70`），Mac 会主动执行 `_setOwnershipViaBTHAL:1` 接管耳机。

---

## 6. 关键数字与阈值速查

| 项目 | 数值 | 所在位置 / 含义 |
| :--- | :--- | :--- |
| 入口最低分数 | `>= 100` | `_smartRoutingAudioRoutingRequest:`（`< 100` 直接跳过） |
| Hijack V2 最低分数 | `>= 200`（`> 0xC7`） | `SRArbitrationManager allowBTHijackWithAudioScore:` |
| 上下文劫持 V3 分数区间 | `200 ~ 301` | 同分且启用 `SRContextualFallbackHijack` 时触发 |
| 系统提示音分数 | `100` | `SystemSoundsAndHaptics` -> `PlayAndRecordNoBluetooth` |
| 通知 / 混音媒体分数 | `201` | `Notice` / `AmbientSound` / `MediaPlayback(Mixable)` |
| 独占媒体 / 闹钟分数 | `301` | `MediaPlayback(NonMixable)` / `Alarm` / `Alert` |
| 来电铃声 / 通话分数 | `401` / `501` | `Ringtone` / `PhoneCall` & `VoiceChat` |
| 手动切回扬声器冷却 | `480s`（`> 0x1DF`） | 480 秒内禁止自动劫持 |
| 对端手动路由保护窗口 | `9s` | 对端 9 秒内手动路由且 `audioRoute == 1` 时跳过 |
| 主动接管对端空闲阈值 | `otherTipiAudioCategory < 101` | `_proactivelyTakeOwnershipOfDevice:` |
| 主动接管 RSSI 阈值 | `>= -69 dBm`（Idle） | `_proactivelyTakeOwnershipOfDevice:` |
| 被劫持后回落扬声器延迟 | `2.0s` | `_mediaRouteHijackResponse:` (`"Hijacked Away"`) |
