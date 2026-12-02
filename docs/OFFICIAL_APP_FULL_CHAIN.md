# 官方 Moondrop Link app 与耳机通信全链路逆向报告

> 回答的问题：官方 app 从**发现设备 → 选择传输 → 建立连接 → 协商 GAIA 版本 → 查询能力 → 激活功能 → 下发控制**，每一步在代码和字节上到底做了什么；HyperDrop 与之差在哪里。
> 分析对象：`moondrop link.apk`（110,710,316 B，SHA256 `04756B49ACFEA523758D86101C96C1824B7B209AE3A8836C07837088E795D2D5`，v2.25.0c），包名 `com.moondroplab.moondrop.moondrop_app`，Flutter（Dart AOT，未混淆，已用 blutter 反编译，见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3）+ 原生（Qualcomm GAIA client 与各芯片私有 SDK）。
> 配套文档：[OFFICIAL_APP_PROTOCOL_REVERSE.md](OFFICIAL_APP_PROTOCOL_REVERSE.md)（平台总览）、[CONTROL_PROTOCOL_BY_MODEL.md](CONTROL_PROTOCOL_BY_MODEL.md)（各机型控制协议）、[PROTOCOL_ANALYSIS_AUDIT.md](PROTOCOL_ANALYSIS_AUDIT.md)（HyperDrop 协议审计）、[RE_REPORT.md](../../docs/RE_REPORT.md)（含 Dart 反编译结果）、[README.md](../../docs/README.md)（文档索引）。本文只写通信链路，不重复平台总览。

路径约定（均相对工作区根目录）：

| 缩写 | 路径 |
|---|---|
| `[QTI]` | `pudding\_work\ml_smali\com\qualcomm\qti\gaiaclient\` |
| `[APP]` | `pudding\_work\ml_smali\com\moondroplab\moondrop\moondrop_app\` |
| `[STR]` | `_re\libapp.strings.txt`（Dart AOT 字符串） |
| `[DART]` | `_dart_re\out\asm\moondrop_app\`（blutter 反编译的 Dart 带注解汇编，可读控制流） |
| `[LOG-M]` | `_logs2\modules_2026-11-15T15_52_31.720557.log` |
| `[LOG-V]` | `_logs2\verbose_2026-11-14T20_55_01.254776.log` |

## 0. 总览

### 0.1 链路

```
Dart UI
  │ connectDeviceBT(name, address, transportType)
  ▼
[APP] native\handlers\BluetoothConnectionHandler
  │ resolveBluetoothType："LOW_ENERGY" → BLE，其余一律 CLASSIC
  ▼
[QTI] core\gaia\GaiaManagerImpl → ConnectionRequest → TransportManagerImpl → BluetoothClientFactory
  ├── LOW_ENERGY → LeGattClient（connectGatt，TRANSPORT_LE）
  └── CLASSIC    → RfcommClient（SPP 上的 insecure RFCOMM）
  ▼ 传输层 CONNECTED
GaiaManagerImpl.start() → V2ApiVersionFetcher 发 00 0A 03 00
  ▼ 收 00 0A 83 00 | 00 04 03 01 → gaiaVersion = 3
VendorHandler.start(3) → V3Vendor.onStarted(3) → QTILV3Vendor.onStarted() → FeaturesFetcher
  │ 发 00 1D 00 01（有后续页再发 00 1D 00 02）
  ▼ 收 [hasMore][id,ver][id,ver]…
QTILV3Vendor.onFeaturesDiscovered：按上报的 feature 建插件，逐个发 00 1D 00 07 <id>（REGISTER_NOTIFICATION）
  ▼
插件启动后才发布能力；之后的查询与控制只对"已上报并激活"的 feature 下发
```

### 0.2 证据等级

| 标记 | 含义 |
|---|---|
| 【一级】 | 反编译 smali 直接读出：方法、行号、常量、调用指令 |
| 【代理读】 | 由并行子代理逐行读出，关键锚点（方法入口、关键常量）已由主代理复查 |
| 【日志】 | `_logs2` 里 HyperDrop 模块在 `com.android.bluetooth` 进程内收到的 GAIA payload（只有设备→手机方向） |
| 【Dart 字符串】 | 只在 `_re\libapp.strings.txt` 里出现名字；控制流见【Dart 汇编】 |
| 【Dart 汇编】 | blutter 反编译的 Dart 带注解汇编（`_dart_re\out\asm\moondrop_app\`），方法名/源码路径可读；见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3 |
| 【推断】 | 由上述证据外推，未逐字节验证 |

日志的边界：`_logs2` 里没有任何官方 app 自己的 GAIA 流量，也没有 HCI/btsnoop 抓包。可用的字节样本全部来自 HyperDrop 模块与 MOONDROP Pudding（`3B:75:4A:DB:15:40`）的会话，且只有接收方向。

### 0.3 一句话结论

- 官方 app 的 native 层**没有"机型→能力/命令"的静态表**。它每次连接都做同一套流程：协商 GAIA 版本 → 向耳机询问支持的 feature → 按返回结果建插件并注册通知。能力是耳机报出来的，不是 app 查表查出来的。
- 指令由 `vendor + feature + type + command` 按位域拼出，feature 同时是"能力编号"和"命令的高 7 位"。能力与命令的对应关系就体现在这里，以及 feature→插件的分发表里。
- 这条链路的每一步都有 smali 行级证据，控制类指令的字节与 HyperDrop 现有命令表逐条一致。差的是流程：HyperDrop 连上后按固定延时盲发一串查询，不做能力查询，也不做通知注册。

## 1. 识别

### 1.1 native 侧的设备发现【一级】

`[QTI]repository\discovery\DiscoveryRepositoryImpl.smali` 的 `fetchDevices(Context, DiscoveryType)`（L576-745）按类型走三条请求：

| 类型 | 请求类 | 实际动作 |
|---|---|---|
| `CONNECTED` | `GetConnectedDevicesRequest` | 依次查 profile 2（A2DP）、profile 1（HEADSET）；`Build.VERSION.SDK_INT >= 33` 时再查 profile 22（LE Audio） |
| `PAIRED` | `GetPairedDevicesRequest` | 系统已配对列表 |
| `DISCOVERED` | `DiscoverClassicDevicesRequest` | 经典蓝牙发现进度 |

`DiscoveryRepositoryData.onProgress(DiscoveryType, FoundDevice)`（L372-438）按 `FoundDevice.equals`（`FoundDevice.smali` L165）去重后累加并 `postValue`。`FoundDevice` 只有 name、address、type 三个有效字段（`getName` L344、`getBluetoothAddress` L288、`getBluetoothType` L316）。

### 1.2 native 层没有机型表

- `[QTI]core\gaia\qtil\vendors\QTILV3Vendor.smali` 的 `buildPlugin(Feature)`（L390-519）用 `QTILFeature.valueOf(featureId)` 的 ordinal 查一张 32 项分发表（`packed-switch` L505，表在 L1205-1239），输入是耳机上报的 feature，不涉及设备名。
- `com\qualcomm\qti\gaiaclient` 全树搜索没有耳机型号字符串。
- 设备身份是连上之后按需问出来的，全部属于 `BASIC`（feature 0x00）插件（`[QTI]core\gaia\qtil\plugins\v3\V3BasicPlugin$COMMANDS.smali`）：

| 命令 | 值 | 含义 |
|---|---|---|
| `V1_GET_SERIAL_NUMBER` | 0x3 | 序列号 |
| `V1_GET_VARIANT` | 0x4 | 变体 |
| `V1_GET_APPLICATION_VERSION` | 0x5 | 固件应用版本（Dart 的 `sendGetOTAVersion` 触发） |
| `V4_GET_DEVICE_BLUETOOTH_ADDRESS` | 0x10 | 蓝牙地址 |
| `V5_GET_SYSTEM_INFORMATION` | 0x11 | 系统信息 |
| `GET_EARBUD_COLOR` / `GET_EARBUD_LANGUAGE` | 0x12 / 0x13 | 颜色 / 语言 |
| `GET_SERIAL_NUMBER_L` / `_R` | 0x14 / 0x15 | 左右耳序列号 |
| `GET_TWS_CONNECTION_STATUS` | 0x16 | TWS 连接状态 |

### 1.3 Dart 侧决定的东西

- `transportType` 与 `chipType` 都由 Dart 传入或解析（【Dart 字符串】`[STR]` L7409 `connectDeviceBT: resolved chipType=`、L7456 `resolveChipTypeForConnection error: uuid=`）。`chipType` 在 native 里只做两件事：配置 BLE GAIA 的封装头（§3.3）和选择 OTA handler。
- 【Native + Dart 汇编】`transportType` 来自**本地 Android 蓝牙设备类型**：`BluetoothDevice.getType()`（`PairedDevicesFetcher.smali:345`，1=CLASSIC/2=LOW_ENERGY/3=DUAL；已连接设备按 GATT profile 22 判 LOW_ENERGY）→ native `FoundDevice.getBluetoothType().name()` 写入 `map["transportType"]`（`BluetoothConnectionHandler.smali:5514-5528`）→ Dart `scanResultTransportType(map)`（`utils/home_device_utils.dart` 0x51635c）→ `BluetoothTransportType.normalize`（`common/BluetoothTransportType.dart` 0x4d1ae8，`null`→`null`，`"LOW_ENERGY"`→LOW_ENERGY，其余→CLASSIC）→ 随 `connectDeviceBT` 交给 native。**不是服务端机型元数据**（`products_all.json` 无此字段）。这解释了 §2 的默认 CLASSIC 行为。详见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3.2。
- Dart 里有 `getDeviceFunc`（`[STR]` L7418-7421）。【Dart 汇编】它来自 `HttpUtils.getDeviceFunc`（`[DART]net/http_utils.dart` 0x4d3a08）：`GET https://cdn-service.moondroplab.tech/api/v1/ota-config-app-resources/all`，query `version,appVersion`，结果缓存为 `cachedDeviceFunc_<…>_`。这就是"机型→功能/资源路由"的服务端来源；`products_all.json` 等已抓接口不含功能清单。**响应体已按 110 款抓取**（`_re_verify/model_routes.json`/`.tsv`）：返回的是 UI/资源路由清单（如 `/jieli/adaptiveancV2`、`/bluetrum/anc`），仅 4/110 有 anc 路由；它**不是 ANC 命令表**，ANC 命令路径由运行时 `GET_SUPPORTED_FEATURES` 的 feature 决定。详见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3.3。

## 2. 传输选择

`[APP]native\handlers\BluetoothConnectionHandler.smali` 的 `resolveBluetoothType(String transportType, String address)`（L5706-5926）【一级】：

1. `transportType` 为 null 时依次查 `pairedDeviceMap[address]["transportType"]`、`connectedDeviceMap[address]["transportType"]`，都没有则取空串。
2. 转大写后 `equals("LOW_ENERGY")` 为真 → `BluetoothType.LOW_ENERGY`，否则一律 `CLASSIC`。

也就是说没有显式声明时走经典蓝牙。`connectDeviceBT` 的三个参数是 name、address、transportType（L1740 / L1756 / L1772）。【Native + Dart 汇编】`transportType` 的源头是**本地系统蓝牙设备类型**（`BluetoothDevice.getType()` → native `map["transportType"]`），Dart `scanResultTransportType`/`BluetoothTransportType.normalize` 只是读取归一化后随 `connectDeviceBT` 回传；云端 `products_all.json` 没有这个字段。详见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3.2。

## 3. 连接

### 3.1 经典蓝牙（RFCOMM / SPP）

| 步骤 | 位置 | 内容 |
|---|---|---|
| 1 | `[QTI]core\bluetooth\client\rfcomm\RfcommClient.smali` `connect(Context, BluetoothDevice)` L924 | 先 `UuidFetcher.fetch(context)`（L939）取 UUID |
| 2 | 私有 `connect(BluetoothAdapter, BluetoothDevice, UUID)` L619 | 记录地址（L631），`adapter.cancelDiscovery()`（L733），置连接状态（L718），启动 `ConnectionThread` |
| 3 | `connection\ConnectionThread.smali` `createSocket` L304 | `BluetoothDevice.createInsecureRfcommSocketToServiceRecord(UUID)`（L367）；抛异常时反射调用 `createRfcommSocket` 兜底（L433） |
| 4 | `ConnectionThread.run()` L979 | `socket.connect()`（L1205）；失败日志 `Exception while connecting:`（L1257） |
| 5 | `RfcommClient.onSocketConnected(BluetoothSocket)` L779 | 期间状态变了就关掉 socket（L822）；否则 `new Communicator(socket, reader).start()`（L868-885） |
| — | `RfcommClient.reconnect()` L1250 | 直接用 `RfcommClient$UUIDS.getSPP()`（L1396），不再取 UUID |

SPP UUID 为 `00001101-0000-1000-8000-00805f9b34fb`。整个 `gaiaclient` 树里创建 RFCOMM socket 的调用只有 L367 这一处，是非加密 socket。

### 3.2 低功耗蓝牙（GATT）

以下行号除特别标注外均为【一级】（`connectGatt`、`createBond`、`requestMtu`、MTU 常量、`ENABLE_NOTIFICATION_VALUE`、`writeDescriptor` 已直接读出），先后顺序与配票细节为【代理读】：

1. `[QTI]core\bluetooth\client\legatt\operations\GattHandler.smali` L1807：`BluetoothDevice.connectGatt(context, autoConnect, callback, 2, 0, handler)`，第 4 个参数 2 即 `TRANSPORT_LE`。全树唯一的 `connectGatt` 调用点。
2. 连上后请求连接优先级 HIGH，等 400 ms。
3. `requestMtu(512)`：`GattConnection.smali` L6603 `const/16 p0, 0x200`；MTU 协商失败时回落 23（L157、L970、L3811 的 `0x17`）。
4. `discoverServices`。
5. 配票诱导：已配对则跳过；否则读 `GaiaData` 特征触发配票，`GattConnection.smali` L3504 `createBond()`，失败重试 3 次、间隔 500 ms。
6. 订阅通知：`GattOperation$EnableNotifications.smali` L316 取 `ENABLE_NOTIFICATION_VALUE`，L382 `writeDescriptor`（CCCD `00002902`）。

GAIA 的 GATT UUID（特征名见 `[QTI]core\bluetooth\client\legatt\CharacteristicUuid$*.smali`）：

| 用途 | UUID |
|---|---|
| 服务 | `00001100-d102-11e1-9b23-00025b00a5a5` |
| 命令（写） | `00001101-d102-11e1-9b23-00025b00a5a5` |
| 响应（通知） | `00001102-d102-11e1-9b23-00025b00a5a5` |
| 数据（通知，RWCP 批量通道） | `00001103-d102-11e1-9b23-00025b00a5a5` |

### 3.3 chipType 只影响 BLE 封装

`[QTI]core\bluetooth\client\legatt\LeGattClient.smali` 的 `wrapAirohaPayload`（L1171-1276）【一级】：`chipType` 等于 `"airoha"` 时，在 GAIA 帧前加 4 字节头 `FF 01 00 <len-4>`（L1195-1228）。写入命令特征时 `WriteType.NO_RESPONSE`，最终出口是 `BluetoothGatt.writeCharacteristic`（`LEGATT\operations\GattHandler.smali` L1546）。

### 3.4 重连

| 参数 | 值 | 位置 |
|---|---|---|
| 单次连接请求内重试 | 最多 2 次，间隔 400 ms | `[QTI]core\requests\qtil\ConnectionRequest.smali` `onError` L989 起（L993 `const/4 v0, 0x2`，L1052 `const-wide/16 p0, 0x190`） |
| 断线后的常规重连间隔 | 500 ms | `[QTI]core\bluetooth\reconnection\ReconnectionDelegate.smali` `attemptToReconnect` L280 起（L466 `0x1f4`） |
| 升级模式 | 100 ms / 5000 ms / 40000 ms 三档 | 同上（L414 `0x64`、L422 `0x1388`、L457 `0xfa0`） |

不可重试的状态（如 `NO_BLUETOOTH`、`DEVICE_NOT_FOUND`）与 BLE 重连使用 `autoConnect=true` 的细节为【代理读】。

## 4. 版本协商

### 4.1 指令编码【一级】

`[QTI]core\gaia\core\v3\packets\V3Command.smali` 的 `buildCommandValue`（L161-225）：

```
commandValue = (feature << 9) + (type << 7) + command
位偏移：command 0-6（7 位），type 7-8（2 位），feature 9-15（7 位）
```

代码里是两次 `add-int/2addr`（L204、L222），`setValue` 是纯 `shl-int`（L262），没有掩码指令。`type` 的取值（`V3PacketType.smali`）：`COMMAND=0`、`NOTIFICATION=1`（+0x80）、`RESPONSE=2`（+0x100）、`ERROR=3`（+0x180）。

线上一个 GAIA packet 的 payload 是 `[vendor u16 大端][commandValue u16 大端][参数…]`（`GaiaPacket.smali` L48-145）。QTIL V3 的 vendor 是 `0x001D`（`V3QTILPlugin.smali` L7-35），版本协商用 GAIA 自身的 vendor `0x000A`（`V2ApiVersionFetcher.smali` L15）。

### 4.2 流程

| 步骤 | 位置 | 内容 |
|---|---|---|
| 1 | `[QTI]core\gaia\GaiaManagerImpl.smali` `start()` L915-953 | 连接状态变为 CONNECTED 后调用；内部 `fetchVersion()`（L458）启动版本插件 |
| 2 | `V2ApiVersionFetcher.smali` `onStarted()` L520-546 | `fetch()`（L78）→ `sendPacket(0x300)`（L82-86） |
| 3 | `V2ApiVersionFetcher.onResponse` L454-518 | 命令是 `0x300` 才处理：`new V2ApiVersion(res.getResponsePayload())`（L474-486），回调 `onVersion`（L491-495） |
| 4 | `GaiaManagerImpl.onVersion(V2ApiVersion)` L711-822 | 取 `getGaiaVersion()`（L724-732），发布 `GAIA_VERSION` 与协议版本，然后 `mVendorHandler.start(gaiaVersion)`（L787-799） |
| 5 | `core\Vendor.smali` `start(int)` L183-236 | CAS 把状态从 STOPPED 改为 STARTED 后调 `onStarted(version)`（L212）；已启动则直接返回 |
| 6 | `core\v3\V3Vendor.smali` `onStarted(int)` L550-668 | `version != 3` → 记录日志、`onNotSupported()`、`stop()`（L600-643）；`version == 3` → `onStarted()`（L652） |

发送的 `0x300` = vendor `0x000A`、feature 0、command `0x300`，线上 4 字节 `00 0A 03 00`。

### 4.3 应答的解析

- `V1V2Packet.getResponsePayload()`（L632）先 `getSubArray(data, 1)` 去掉第 1 个字节；`getStatus()`（L687-694）读的就是这个字节。
- `[QTI]core\gaia\core\version\V2ApiVersion.smali` 构造函数（L25-124）：`protocolVersion = payload[0]`（L37-48），`apiVersionMajor = payload[1]`（L55-63），`apiVersionMinor = payload[2]`（L70-78），`gaiaVersion = apiVersionMajor`（L82）。

实测样本【日志】`[LOG-M]` L13747：`00 0A 83 00 | 00 04 03 01`，即 vendor `0x000A`、RESPONSE（`0x800`）、command `0x300`；状态 `0x00`；protocolVersion 4，API 3.1；`gaiaVersion = 3`，V3 vendor 启动。

`QTILManagerImpl` 的构造函数同时注册了 V1/V2 vendor（键 1、2，`addV1V2Vendor` L258-331）和 V3 vendor（键 3，`addV3Vendor` L333-379），由协商结果决定哪一个真正工作。

### 4.4 发送帧的版本号

`[QTI]core\gaia\core\sending\GaiaSenderWrapper.smali`【一级】：`DEFAULT_PROTOCOL_VERSION = 1`（L20）；`sendData`（L731-798）用当前的 `protocolVersion` 字段组帧；订阅者 `GaiaSenderWrapper$protocolSubscriber$1.onProtocolVersion(long)`（L146-211）在版本大于 4 时只打日志 `unsupported version`，否则采用设备上报的值；协议出错时重置为 1（L107-111）。所以协商帧是 v1，协商之后的帧用设备上报的版本（Pudding 为 4）。

## 5. 能力查询

### 5.1 触发

`QTILV3Vendor.onStarted()`（L2645）→ `fetchFeatures()`（L2665 → L1368）→ `featuresFetcher.start()`（L1392）。`[QTI]core\gaia\qtil\plugins\v3\FeaturesFetcher.smali` 的 `onStarted()`（L500-528）只做一件事：`sendPacket(1)`。

### 5.2 指令与应答格式【一级】

| 方向 | payload | 说明 |
|---|---|---|
| 手机→耳机 | `00 1D 00 01` | `V1_GET_SUPPORTED_FEATURES` |
| 手机→耳机 | `00 1D 00 02` | `V1_GET_SUPPORTED_FEATURES_NEXT`，上一页 `hasMore=1` 时发 |
| 耳机→手机 | `00 1D 01 01 …` / `00 1D 01 02 …` | RESPONSE |

应答参数区（`[QTI]core\gaia\qtil\data\GetSupportedFeaturesData.smali` 构造函数 L33-135）：

```
[0]     hasMore：1 表示还有下一页
[1..]   (featureId, version) 字节对，逐对追加到列表
```

常量：`FEATURES_LIST_OFFSET = 0x1`（L7）、`MORE_DATA_OFFSET = 0x0`（L13）、`MORE_DATA_VALUE = 0x1`（L15）。循环从下标 1 开始，每次读 `getUINT8(v2)` 和 `getUINT8(v2+1)`，步进 2（L81-131）。这是字节对列表，不是位图。

`FeaturesFetcher.onResponse`（L288-498）只接受 command 1 或 2（L292-318）；`hasMore` 为真就 `sendPacket(2)` 取下一页（L383-395），否则包装成 `SupportedFeatures` 回调 `onSupported`（L404-421）。

### 5.3 feature 编号表

`[QTI]core\gaia\qtil\data\QTILFeature.smali` 的 `<clinit>`（L320-1007）【一级】，共 32 个：

| 值 | 名称 | 值 | 名称 | 值 | 名称 |
|---|---|---|---|---|---|
| 0x00 | BASIC | 0x0B | GESTURE_CONFIGURATION | 0x16 | TOUCHV2 |
| 0x01 | EARBUD | 0x0C | STATISTICS | 0x17 | AUDIO_RESOURCE |
| 0x02 | ANC | 0x0D | BATTERY | 0x18 | POWER_CONTROL |
| 0x03 | VOICE_UI | 0x0E | VOICE | 0x19 | POWER_TIMEOUT |
| 0x04 | DEBUG | 0x0F | DAC_GAIN | 0x1A | TOUCHV3 |
| 0x05 | MUSIC_PROCESSING | 0x10 | CODEC_TYPE | 0x1B | DYBASS |
| 0x06 | UPGRADE | 0x11 | LIGHT_SENSOR | 0x1C | 未使用 |
| 0x07 | HANDSET_SERVICE | 0x12 | SPATIAL_AUDIO | 0x1D | AUDIO_FILE_STORAGE |
| 0x08 | AUDIO_CURATION | 0x13 | LED | 0x1E | LR_CHANNEL |
| 0x09 | EARBUD_FIT | 0x14 | ONEBRINGTWO | 0x1F | TOUCHV4 |
| 0x0A | VOICE_PROCESSING | 0x15 | BT_ADDRESS | 0x20 | ANC_V2 |

### 5.4 拿到列表之后

`QTILV3Vendor.onFeaturesDiscovered(SupportedFeatures)`（L1766-2061）【代理读，入口与 `buildPlugin`、`startPlugin` 已复查】：

1. 找 `BASIC`。找不到就记日志 `BASIC feature not provided`、发布 `NOT_SUPPORTED` 错误并返回空列表（L1886-1903）：没有 BASIC 就什么都不支持。
2. `addBasicPlugin(basicFeature.version)`（L1858-1871），把 BASIC 从列表移除。
3. 对剩下的每个 feature：`initPlugin(basicPlugin, feature)`（L1985）→ `buildPlugin(feature)`（L1447）→ `startPlugin(...)`（L1505）。app 没实现的 feature 记日志 `QTIL feature not supported by application` 后跳过（L1463-1485）。每两个插件之间 `Thread.sleep(20)`（L1922-1929、L2003-2009）。

`buildPlugin` 的分发表把 feature 映射到插件类，例如 feature 0x02（ANC）→ `V3ANCPlugin`（`:pswitch_167`，L1139-1157）。

### 5.5 失败路径【代理读】

| 情况 | 结果 |
|---|---|
| 查询出错 | `FeaturesFetcher.onError`（L90-158）/ `onFailed`（L170-255）→ `QTILV3Vendor.onFeaturesError`（L2063-2120）→ 发布错误 |
| 列表里没有 BASIC | 所有 feature 记为不支持（`publishUnsupportedFeatures`，L2221-2329） |
| Dart 侧查询 | `DeviceInfoHandler.handleGetIfFeatureExists`（L2628-2675）【一级】调 `featuresRepository.isFeatureAvailable(QTILFeature.LIGHT_SENSOR)`，把布尔值回给 Dart |

native 不会把 feature 列表推给 Dart，Dart 只能逐个询问某个 feature 是否存在。

## 6. 激活：注册通知

`startPlugin`（L2331-2393）在 `addPlugin`（L2335）之后调用 `basicPlugin.registerNotification(feature, starter)`（L2388）。

`[QTI]core\gaia\qtil\plugins\v3\V3BasicPlugin.smali` 的 `registerNotification(QTILFeature, PluginStarter)`（L5001-5086）【一级】：

- 缓存 starter，键是 `feature.getValue()`（L5005-5025）。
- 超时 2000 ms（L5030-5053，`const-wide/16 0x7d0`）。
- 参数区是 1 字节 featureId（L5058-5079）。
- `sendPacket(0x7, payload, params)`（L5083-5086），`0x7` 即 `V1_REGISTER_NOTIFICATION`（`V3BasicPlugin$COMMANDS.smali` L42）。

线上的手机→耳机字节是 `00 1D 00 07 <id>`。

固件回 RESPONSE（`00 1D 01 07`）后，`onNotificationRegistered`（L635-699）调用 `starter.start()`（L675），插件启动并发布 `publishFeatureSupported(feature, version)`。注册失败只记日志（`onNotificationRegistrationFailed`，L2158-2199），插件不启动。UPGRADE feature 的启动额外延迟 1000 ms（`lambda$startPlugin$0`，L1598-1676）。这一段的回调链为【代理读】。

固件不支持 `0x7` 时会怎样，代码里没有专门处理，也没有抓到过这种样本，属于未证实。

## 7. 控制指令

### 7.1 命令常量

以下取自各插件的 `$COMMANDS.smali`【一级】，HyperDrop 现有命令表的字节与之逐条一致。

| 功能 | feature | 手机→耳机 | 耳机→手机（RESPONSE） |
|---|---|---|---|
| ANC_V2 查询 / 设置 | 0x20 | `00 1D 40 03` / `00 1D 40 04 <mode>` | `00 1D 41 03 <mode>` / `00 1D 41 04 <mode>` |
| AUDIO_CURATION 查询 / 设置 | 0x08 | `00 1D 10 03` / `00 1D 10 04 <mode>`（单字节） | `00 1D 11 03` / `00 1D 11 04 <mode>` |
| ANC（V1）查询 / 设置 | 0x02 | `00 1D 04 04` / `00 1D 04 05 <mode>` | `00 1D 05 04` / `00 1D 05 05` |
| 增益查询 / 设置 | 0x0F | `00 1D 1E 01` / `00 1D 1E 02 <g>` | `00 1D 1F 01 <g>` / `00 1D 1F 02` |
| LED 查询 / 设置 | 0x13 | `00 1D 26 01` / `00 1D 26 02 <0\|1>` | `00 1D 27 01 <s>` / `00 1D 27 02` |
| 空间音频状态 | 0x12 | `00 1D 24 01` / 设置 `00 1D 24 02` | `00 1D 25 01` / `00 1D 25 02` |
| 头部追踪 | 0x12 | `00 1D 24 03` / 设置 `00 1D 24 04` | `00 1D 25 03` / `00 1D 25 04` |
| 编解码 LC3 / LDAC / LHDC | 0x10 | 查询 `00 1D 20 01` / `02` / `05`；设置 `00 1D 20 03` / `04` / `06` | `00 1D 21 <同号>` |
| 语音配置 查询 / 设置 | 0x0E | `00 1D 1C 01` / `00 1D 1C 02 <参数>` | `00 1D 1D 01` / `00 1D 1D 02` |
| 双连状态 查询 / 设置 | 0x14 | `00 1D 28 01` / `00 1D 28 02` | `00 1D 29 01` / `00 1D 29 02` |
| 电量：支持哪些电池 / 各电量 | 0x0D | `00 1D 1A 00` / `00 1D 1A 01 <id…>` | `00 1D 1B 00 <id…>` / `00 1D 1B 01 <id lvl>…` |

几点说明：

- 电量先问支持哪些电池，再用返回的 id 列表查电量。id 与部位的对应由 `BatteryLevel` 的解析决定，应答是 `(batteryType, level%)` 字节对，`0xFF` 表示未知。
- `AUDIO_CURATION` 的 `SET_MODE`（`0x04`）参数区是 1 字节模式值，不是位掩码。
- `ANC_V2` 的 `mode` 在 native 里只做 `0 <= mode < 6` 的范围检查后原样下发，序号的含义由 Dart 决定。
- ERROR 类型（`+0x180`）的参数区第 1 字节是状态：`0x01` FEATURE_NOT_SUPPORTED、`0x02` COMMAND_NOT_SUPPORTED、`0x03` NOT_AUTHENTICATED、`0x04` INSUFFICIENT_RESOURCES、`0x05` AUTHENTICATING、`0x06` INVALID_PARAMETER、`0x07` INCORRECT_STATE、`0x08` IN_PROGRESS、`0xFF` 表示 feature 自定义错误（`[QTI]core\gaia\core\v3\packets\ErrorPacket.smali` L17-56，`V3ErrorStatus.smali` L172-316）。

### 7.2 发送路径

Dart 调的是语义化方法名，不带任何命令字节。以 ANC_V2 为例【一级】：

1. `[APP]native\NativeMethodDispatcher.smali` `dispatch`（L67-140）按方法名把 `MethodCall` 转给各 handler。
2. `native\handlers\AncV2Handler.smali`：`setAncV2Mode`（L4081）→ `handleSetAncV2Mode`（L1817-1968），取参数 `mode`，检查 `0 <= mode < 6`，调用 `AncV2Plugin.setCurrentMode(mode)`（L1968）。
3. `[QTI]...\plugins\v3\V3AncV2Plugin.smali` `setCurrentMode`（L1447-1454）→ `sendPacket(0x4, [mode])`。
4. `core\Plugin.smali` 取 `packet.getBytes()`（L905）→ `GaiaSender.sendData`（L929）→ `GaiaSenderWrapper`（L731-797）→ 传输层 → `BluetoothGatt.writeCharacteristic`（`GattHandler.smali` L1546）。

命令字节全部在 native 的高通协议栈里拼出来。Dart 层（`[STR]` L65046 `setAncV2Mode`、L65036 `setANCMode`、L43756 `_setEq`、L52029 `bleSourceSetPresetEq` 等）只有方法名和语义参数（模式序号、预设序号、增益 dB）。【Dart 汇编】`setAncV2Mode` 的 wire 序号来自 UI 序号恒等映射：`DeviceV3.dart`（0x7d2764 `_handleSetANCIndexEventV2`→`toStandardAncIndexV2` 0x7d29b8）→ `Mock.standardAncIndexMapV2`=`[0,1,2,3,4,5]`（`common/Mock.dart` 0x7d11ec）；模式语义放在 i18n 标签里（`anc_effect1`=基础降噪/2=抗风噪/3=自适应降噪/4=LIVE 降噪）。也就是说 §7.2 native 看到的 `mode` 直接就是 UI 序号，没有机型查表，也没有语义重命名。详见 [RE_REPORT.md](../../docs/RE_REPORT.md) §3.1。

### 7.3 超时

`[QTI]core\gaia\core\sending\Parameters.smali` 的无参构造（L21-43 → L75-158）【一级】：默认超时 10000 ms（L153 `const-wide/16 p6, 0x2710`）。`V3Plugin.getDefaultTimeout()`（L114-122）同为 `0x2710`。版本协商、能力查询这类 `sendPacket(int)` 走的就是这个默认值；注册通知单独指定 2000 ms。

### 7.4 日志里出现过的字节【日志】

`[LOG-M]` 中 HyperDrop 模块收到的 GAIA payload（设备→手机方向，受控设备 MOONDROP Pudding）：

| 行 | payload | 含义 |
|---|---|---|
| L13747 | `00 0A 83 00 00 04 03 01` | 版本协商应答：状态 0，协议版本 4，API 3.1 |
| L13749 | `00 1D 41 03 00` | ANC_V2 查询当前模式应答 |
| L13751 | `00 1D 1F 01 00` | 增益查询应答，值 0 |
| L13753 | `00 1D 27 01 00` | LED 状态应答，值 0 |
| L13755 | `00 1D 1B 00 01 02` | 支持的电池 id 为 1、2 |
| L13757 | `00 1D 1B 01 01 64 02 64 03 55` | 电量：id 1→100%，id 2→100%，id 3→85% |
| L13811 | `00 1D 41 04 01` | ANC_V2 设置模式应答，模式 1 |
| L13813 | `00 1D 41 03 01` | ANC_V2 查询当前模式应答，模式 1 |

这份日志里没有 `00 1D 01 01`（能力列表）和 `00 1D 01 07`（注册通知应答）：HyperDrop 现有代码不发能力查询，所以 Pudding 实际会上报哪些 feature、是否支持注册通知，目前没有样本。

## 8. 帧格式

### 8.1 RFCOMM 帧【一级】

`[QTI]core\gaia\core\transport\TransportProtocol$Rfcomm$Frame.smali` 的 `format(long version, byte[] payload, boolean hasChecksum)`（L313-519）：

```
偏移 0   0xFF            SOF
偏移 1   version         协议版本
偏移 2   flags           bit0 = 带校验，bit1 = 长度扩展
偏移 3   length          1 字节；置了扩展标志时是 2 字节
之后     payload         4 字节命令头 + 参数
末尾     checksum        仅在带校验标志时存在
```

- `length = payload.length - 4`（L322-325），只算 4 字节命令头之后的参数长度；小于 0 记 0，版本小于 4 时最大 `0xFE`，否则最大 `0xFFFF`，超过 `0xFF` 置长度扩展标志（L344-402）。
- 默认不带校验：`GaiaFormatter$Rfcomm.smali`（L22-66）默认 `hasChecksum=false`，`GaiaFormatter$Companion.getFormatter`（L68-158）对 CLASSIC 也用不带校验的实例。校验算法在 native 方法 `calculateChecksumNative` 里，默认流程不会用到。
- 例：查询 ANC_V2 模式（4 字节头、无参数）是 `FF 04 00 00 00 1D 40 03`；版本协商是 `FF 01 00 00 00 0A 03 00`。

接收端 `GaiaReader$Rfcomm.read(int)`（L169 起）按同样的布局取 SOF、version、flags、length（带扩展时在偏移 3 读 UINT16，L260-344），校验字节位置由 `getChecksumOffset` 给出（L373-389），期望长度对不上时记日志（L501-513）；凑齐一个完整帧后回调 `onDataFound`。

### 8.2 BLE 帧

BLE 没有额外帧头（`GaiaFormatter$LeGatt` 直接透传 payload）。Airoha 机型的 BLE 链路在 payload 前加 `FF 01 00 <len-4>`（§3.3）。例如 ANC_V2 设模式 1：`FF 01 00 01 00 1D 40 04 01`。

## 9. 与 HyperDrop 的对比

### 9.1 一致的部分

| 项 | HyperDrop | 官方 |
|---|---|---|
| 帧格式 | `device/protocol/GaiaTransport.kt`：`FF <ver> <flags> <len>` + payload，长度只算参数 | 相同，且默认无校验 |
| 发送帧版本 | 协商用 v1，其余固定 v4 | 协商用 v1，其余用设备上报的版本（Pudding 为 4） |
| 版本协商字节 | `00 0A 03 00` | 相同 |
| 控制命令字节 | §7.1 全部 | 逐条相同 |
| 能力列表解析 | 已是字节对 | 相同 |
| SPP UUID | `00001101-0000-1000-8000-00805f9b34fb` | 相同 |

### 9.2 差异

| 环节 | 官方 | HyperDrop（分支基线 `f479910`） |
|---|---|---|
| 识别 | 系统已连接/已配对列表，不认型号；能力问耳机 | 按设备名最长别名匹配出机型档案，能力来自档案声明 |
| 连接触发 | Dart 调 `connectDeviceBT` | A2DP 连接状态的 hook |
| socket | 非加密 RFCOMM | 加密 RFCOMM（`createRfcommSocketToServiceRecord`） |
| 连上之后 | 协商 → 查能力 → 建插件 → 注册通知 → 再查询 | 按固定间隔依次发协商、ANC、增益、LED、支持电池、电量，间隔合计 560 ms；不等应答，协商结果只打日志 |
| 能力查询 | 每次连接都查，带分页 | 只有通用/探测命令表实现了；`PuddingCommandTable` 没有覆盖 `querySupportedFeatures`，已验证机型从不查询 |
| feature 版本 | 保留，并用于选择命令变体 | 丢弃 |
| 注册通知 `0x7` | 每个插件启动前都做 | 没有 |
| ERROR 包 | 解析状态码 | 不解析，落到 `Unknown` |
| 支持哪些电池的应答 | 解析出 id 列表后再查电量 | 不解析，电量查询用写死的 id |
| 状态查询 | 只对已上报的 feature 发 | 全部无条件发 |
| 超时 | 默认 10000 ms，注册 2000 ms | 没有逐命令超时 |
| 重连 | 单次请求内最多重试 2 次、间隔 400 ms；断线后由 `ReconnectionDelegate` 重连，常规档 500 ms | 固定 120 s |

### 9.3 复刻实现（原实验分支，已并入 main）

`experiment/official-replica-chain` 分支的实现已并入 main（合并提交 `3c34494`）。它在 RFCOMM 传输上把连上之后的流程改成官方顺序。握手是一个纯 Kotlin 状态机（`pods/gaia/GaiaHandshake.kt`，时间由外部注入），由 `DeviceSession` 在连接协程里驱动：

1. socket 连上后先启动读线程，随即向界面发 `connected` 与 `ACTION_PODS_CONNECTED`，握手在后台进行，可随时取消。
2. 协商：发 `00 0A 03 00`（v1 帧），最多等 10000 ms。`status != 0` 或 `gaiaVersion != 3` 都算失败。
3. 查能力：发 `00 1D 00 01`，`hasMore` 就发 `00 1D 00 02`，最多等 10000 ms；保存 `id → version`，后面的页覆盖前面的。没有 BASIC（id 0）算失败。
4. 激活：按上报顺序，对其中 HyperDrop 会用到的 feature 连着发 `00 1D 00 07 <id>`，间隔 20 ms。应答里带 feature id，按 id 对应；没带 id 且只有一个在等时也算它。每个注册 2000 ms 期限，总预算 4000 ms。
5. 保存能力快照（`id → version`、每个注册的结果），重发一次 `connected` 让界面重算能力，然后只对"已上报且注册没有被拒绝"的 feature 发状态查询。

握手之后发送帧的版本号取协商结果（`protocolVersion`，超过 4 则仍用 1），不再固定 v4。

与官方有意不同的地方：

| 项 | 官方 | 实验分支 | 原因 |
|---|---|---|---|
| 传输 | BLE 与经典蓝牙 | 只有经典蓝牙 RFCOMM | BLE GAIA 通道尚未实现 |
| 协商失败、版本不是 3、没有 BASIC、查询出错或超时 | 停止 V3 vendor | 退回原有的固定序列，能力用静态档案 | 未实现 V1/V2 流程，保证现有功能不回退 |
| 连接触发 | Dart 调 `connectDeviceBT` | A2DP 连接状态的 hook；另外在界面初始化、刷新状态时核对系统已连接的 A2DP 设备，有已连接而没会话的受支持耳机就补建会话 | 蓝牙进程或模块重启后不会再收到连接事件；界面主动断开后不再补建 |
| socket | 非加密 RFCOMM | 先非加密，失败再加密 | 保留原有加密路径作为兜底 |
| 注册通知的等待 | 每个注册 2000 ms，各自独立 | 一个应答都没收到时，到最早的那个期限就结束，全部记为未知，只按上报列表判断能力；收到过应答时，未应答的到期记为拒绝；总预算 4000 ms | 没有 Pudding 的样本，避免长时间卡在激活阶段 |
| 注册时同时有多个在等，收到不带 feature id 的 ERROR | 按 command 对象区分 | 不立即判定，留给各自的期限 | 应答里没有请求回显 |
| 分页 | 直到 `hasMore=0` | 最多 8 页，超过时在快照里标记截断 | 防御性上限 |
| 状态 `connected` 的时机 | 传输连上即连接态 | socket 连上就发 `connected`，握手在后台进行 | 不让不回应 GAIA 的设备多等 10 s |
| 支持哪些电池的等待 | 默认 10000 ms | 2000 ms 没有应答就退回命令表的默认 id | 工程取值 |
| 重连 | 单次请求内最多重试 2 次、间隔 400 ms；断线后由 `ReconnectionDelegate` 重连 | 前两次间隔 400 ms，之后仍是 120 s | 缩短瞬断后的恢复时间，其余保持原样 |
| 能力快照的传递 | 同一进程 | 蓝牙进程把快照放在连接状态广播里发给 app 进程；MIUI 蓝牙、妙享面板所在进程仍用静态档案 | 各进程的 `DeviceRegistry` 互不相通 |
| 手动刷新状态 | 随时可查 | 握手进行中跳过，握手结束时会自动查一遍 | 避免与握手交错 |
| ANC 模式与增益的线值映射 | ANC 序号 0-5 的 wire 映射为恒等；语义在 i18n 标签，默认 UI 顺序未被汇编钉死 | 保留各机型现有真机映射（[RE_REPORT.md](../../docs/RE_REPORT.md) §3.1 认为它仍权威） | 恒等映射已证，但默认列表顺序/各机型显示规则仍有开放项 |

能力判定顺序：静态档案 → 运行时观察（只开不关）→ 本次连接的快照作为上限（没上报或被拒绝的 feature 关闭对应能力）→ 用户的手动开关（最后生效，优先级最高）。头部追踪和 ANC 实现方式没有对应的 feature，不做限制。

## 10. 未证实清单

| 项 | 现状 |
|---|---|
| Pudding 实际上报的 feature 列表 | 没有样本。实验分支每次连接都会查询，日志 `handshake complete:` 一行会列出上报的 feature、版本和被拒绝的注册 |
| Pudding 是否支持注册通知 `0x7` | 没有样本。实验分支在不支持时只按上报列表判断能力，日志会写 `no registration acknowledged` |
| 官方 app 自己的收发字节 | 没有任何抓包；只有 HyperDrop 模块的单向接收日志 |
| 发送方向的字节 | 日志里没有，TX 是由应答和代码反推的 |
| `transportType` 的判定逻辑 | **已证（Native + Dart 汇编）**：源头是本地 `BluetoothDevice.getType()`（`PairedDevicesFetcher.smali:345`）→ native `FoundDevice.getBluetoothType().name()` 写入 `map["transportType"]`（`BluetoothConnectionHandler.smali:5514-5528`）；Dart `scanResultTransportType`/`BluetoothTransportType.normalize` 只做读取归一化并回传，`LOW_ENERGY`→BLE、其余→CLASSIC（[RE_REPORT.md](../../docs/RE_REPORT.md) §3.2）；`chipType` 的 UUID→枚举映射 `resolveChipTypeForConnection` 仍未挖 |
| `getDeviceFunc` 返回的内容与用途 | 端点已证（Dart 汇编 `net/http_utils.dart` 0x4d3a08）；**响应体已按 110 款抓取**（`_re_verify/model_routes.json`/`.tsv`）：返回 UI/资源路由清单（如 `/jieli/adaptiveancV2`、`/bluetrum/anc`），仅 4/110 有 anc 路由；**不是 ANC 命令表**，命令路径由运行时 feature 决定（[RE_REPORT.md](../../docs/RE_REPORT.md) §3.3） |
| ANC 模式序号 0-5 的含义、各机型功能界面的显示规则 | 序号→wire 恒等映射已证（[RE_REPORT.md](../../docs/RE_REPORT.md) §3.1）；i18n 语义标签已证；**默认 UI 列表顺序未被汇编钉死且可被用户拖拽改写** |
| 未注册通知时 feature 的命令是否可用 | 官方总是先注册再使用，没有反例样本 |
| BLE GAIA 通道的完整时序 | 代码已读，HyperDrop 未实现，也没有实测 |
| 版本号如何逐项影响命令变体 | 只确认了 BASIC 版本大于等于 2 时会写协议参数这一个用法 |
| 各 feature 的完整参数格式 | 只核对了 §7.1 列出的命令 |
| OTA 与 EQ 系数 | 不在本文范围，见配套文档 |
