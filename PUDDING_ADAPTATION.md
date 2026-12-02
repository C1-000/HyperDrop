# MOONDROP PUDDING 适配说明

## 设备与连接

- 目标：**MOONDROP PUDDING / MD-TWS-056**
- HyperOS 内部兼容 Device ID：`01010607`
- Classic Bluetooth RFCOMM / SPP
- UUID：`00001101-0000-1000-8000-00805f9b34fb`
- 业务协议：Qualcomm GAIA v4

`01010607` 仅用于 HyperOS 高级耳机能力兼容，不代表真实水月雨型号 ID。

### 连上之后的握手

顺序与官方 app 相同（`pods/gaia/GaiaHandshake.kt`，细节和证据见 `docs/OFFICIAL_APP_FULL_CHAIN.md`）：

| 步骤 | 发送 | 期望的应答 | 超时 |
|---|---|---|---|
| 协商 | `00 0A 03 00`（v1 帧） | `00 0A 83 00 <status> <protocol> <major> <minor>`，`major == 3` 才继续 | 10000 ms |
| 查能力 | `00 1D 00 01`，`hasMore` 时再发 `00 1D 00 02` | `00 1D 01 01/02 <hasMore> (<id> <version>)*` | 10000 ms |
| 注册通知 | 按上报顺序连发 `00 1D 00 07 <id>`，间隔 20 ms | `00 1D 01 07 <id>`；拒绝时 `00 1D 01 87 <status>` | 每个 2000 ms，总预算 4000 ms |
| 状态查询 | 只对已上报且注册没被拒绝的 feature 发 | — | — |

- 协商之后发送帧用设备上报的协议版本（Pudding 为 v4）。
- 每次连接保存一份能力快照。界面的能力 = 机型档案 → 运行时观察 → 快照作为上限 → 用户手动开关。耳机没有上报的 feature，或注册被拒绝的 feature，对应的能力会关闭。例如没有上报 `CODEC_TYPE`（0x10）时不显示编码切换，没有上报 `BATTERY`（0x0D）时不显示电量。
- 耳机对注册通知一个都不应答时，只按上报列表判断能力。
- ANC 命令族也由上报的 feature 决定，与能力门控同一个权威：`0x20` → ANC_V2（`00 1D 40`），`0x02` → ANC_V1（`00 1D 04`），`0x08` → AUDIO_CURATION（`00 1D 10`）；多个 feature 同时上报时按实机验证的 `ancPathFrom` 优先级取舍：AUDIO_CURATION (`0x08`) > ANC_V2 (`0x20`) > ANC_V1 (`0x02`)。PUDDING 实机只上报 `0x20`，因此字节不变。wire 档位表仍以真机验证结果为准。
- 协商失败、协议版本不是 3、列表里没有 `BASIC` 时，退回原来的固定序列（依次查询协商版本、ANC、增益、指示灯、电量，不等应答），能力按机型档案显示。
- 界面在 socket 连上时就显示已连接，握手在后台进行；日志里 `handshake complete:` 一行列出上报的 feature、版本和被拒绝的注册。

## 噪声控制

PUDDING TX：`00 1D 40 04 <mode>`；回包：`00 1D 41 04 <mode>`。

`mode` 采用 Qualcomm ANC_V2 标准枚举：

| 功能 | mode |
|---|---:|
| 关闭 | `00` |
| 降噪（基础 / ANC ON） | `01` |
| 通透 | `02` |
| 抗风噪 | `03` |
| 自适应降噪 | `04` |

三档映射：基础 → `01`，自适应 → `04`，抗风噪 → `03`。

> 早期文档把「自适应 → `01`、基础 → `04`」写反了（`01`/`04` 互换了）。按错误表下发时，
> 选「基础」实际切到抗风噪、选「自适应」实际切到基础、选「抗风噪」实际切到自适应，
> 即每个档位都落到相邻档。真机上据此反推得到上面的正确顺序。

## 耳机端 ANC 状态同步

- 持续监听 `00 1D 41 03/04 <mode>`；如果耳机固件在长按切换时主动上报，UI 会立即更新。
- 若固件没有主动推送，则每约 3 秒发送一次 `00 1D 40 03` 查询当前 ANC。
- 同一轮轮询随后发送 `00 1D 1A 00` 与 `00 1D 1A 01 01 02`，同步刷新左耳 / 右耳 / 充电盒电量。
- 检测到 ANC 实际发生变化时，会额外立即补一次三路电量查询。

## 电量

模块直接读取 PUDDING GAIA 电量，不把 Android 的单一 Bluetooth Battery 当作左右耳/充电盒三路电量。

- 先发 `00 1D 1A 00` 问支持哪些电池，收到 `00 1D 1B 00 <id>*` 后立刻发 `00 1D 1A 01 <id>*` 查电量。
- `00 1D 1A 00` 2000 ms 没有应答时，按默认的 id 查询：`00 1D 1A 01 01 02`，再由应答决定是否有充电盒。
- 回包：`00 1D 1B 01 (<id> <level>)*`
- 类型 `1`：左耳
- 类型 `2`：右耳
- 类型 `3`：充电盒

单次回包缺少某组件时保留该组件最近一次有效值。

## 增益与指示灯

- 增益查询：`00 1D 1E 01`
- 增益设置：`00 1D 1E 02 <level>`，`00/01/02 = 低/中/高`
- 指示灯查询：`00 1D 26 01`
- 指示灯设置：`00 1D 26 02 <state>`，`00/01 = 关/开`

## HyperOS 接入

LSPosed 作用域：

- `com.android.bluetooth`
- `com.xiaomi.bluetooth`
- `com.milink.service`
- `com.android.systemui`
- `com.android.settings`

Focus Island 采用 OppoPods 的 Xiaomi 耳机通知结构和 HyperOriG 的 `FocusNotification.buildV3` 路线。3.45 在 `com.xiaomi.bluetooth` 应用生命周期就注册广播接收器，并使用新的 `hyperdrop_focus_island_v2` 通知通道，避免旧通道状态或构造函数时序导致岛消失。岛点击入口固定为 HyperDrop `PopupActivity`；弹窗“更多”再进入 HyperOS 原生 `MiuiHeadsetActivity`，因此焦点岛显示与系统耳机页面互不冲突。

系统中存在两类页面：

1. `MiuiHeadsetActivity`：HyperOS 高级耳机页面，用于兼容 `01010607`、产品图及高级耳机能力。
2. `BluetoothDeviceDetailsFragment`：系统「已配对的蓝牙设备」详情页，用于通话/媒体音频、LHDC、低延迟、与本机音量同步等系统 Profile/厂商控制。

前身 3.46 版本优先直接打开 `BluetoothDeviceDetailsFragment`；若 HyperOS 禁止第三方直接启动 `SubSettings`，则通过已注入 `com.android.settings` 的进程桥接，由 Settings 自己打开同一页面。


## HyperOS 原生 ANC 三档显示

`01010607` 对应的 HyperOS 模板自身带四档 ANC 控件。3.49 不删除系统 View，也不依赖修改系统 SeekBar 的 `max`；保留系统对象但隐藏原四档 slider/标签，并在相同区域放置三段 PUDDING 控件：基础 / 自适应 / 抗风噪。


## 3.45 页面路由

- Focus Island -> `PopupActivity`（不变）。
- HyperOS 官方高级耳机入口 `MiuiHeadsetActivity` -> `PuddingDetailActivity`。
- `PuddingDetailActivity` -> `BluetoothDeviceDetailsFragment` 可访问系统 LHDC、低延迟、音量同步等功能。

## 3.47 状态同步与增益修正

- 取消每约 3 秒的 ANC/电量 RFCOMM 轮询，改为事件驱动。连接、页面打开或手动刷新时进行一次状态查询。
- 收到耳机本体 ANC 模式变化上报时立即同步界面，并顺手刷新左耳、右耳、充电盒电量。
- 修正 PUDDING 增益方向：界面低/中/高对应协议值 2/1/0。
- 仓库根目录加入 `SUMMARY`，用于 LSPosed 模块仓库首页摘要。
