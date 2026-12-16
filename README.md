# Photon MCP

独立的 Minecraft Java 版 Photon 特效创作工具。通过 MCP 管理原生 FX 工程、编辑发射器和时间轴、调整相机、截取场景、保存并导出。游戏端只依赖 NeoForge、Photon 和 Photon 自己的运行库，桥使用 Node.js 20+。可与 [Minecraft MCP](https://github.com/Unitego-Well/minecraft-mcp) 同时运行，两者使用独立端口、进程绑定和控制授权。

## 安装

从 [Releases](https://github.com/Unitego-Well/photon-mcp/releases/latest) 下载 `photon-mcp-1.0.0.jar` 和 `photon-mcp.mjs`。将 JAR 加入已安装 Photon 的测试客户端，使用已有的游戏启动方式。官方 Photon 及其依赖由项目自行提供。

| 组件 | 验证版本 |
| --- | --- |
| Minecraft Java 版、Java | 26.1.2、25 |
| NeoForge | 26.1.2.130 |
| Photon | 26.1.2.12 |
| LDLib2 | 26.1.2.49 |
| KilaGraph | 26.1.0.18 |

游戏端监听 `127.0.0.1:19878`。多实例时为游戏 JVM 指定 `-Dphoton.mcp.port=19878`，同时给桥设置相同的 `PHOTON_MCP_PORT`。用绝对路径配置 MCP 客户端。

```json
{
  "mcpServers": {
    "photon": {
      "command": "node",
      "args": ["/absolute/path/photon-mcp.mjs"],
      "env": {"PHOTON_MCP_PORT": "19878"}
    }
  }
}
```

## 从新工程到导出

1. 调用 `photon_status` 核对进程，读取 `effect_capabilities` 和 `effect_state`。进入世界，关闭其他游戏菜单，执行 `photon_enter_control_mode`。
2. 用 `effect_create` 提交 `{"kind":"fx","name":"Spark"}`。编辑器使用游戏内标签页，初始预览暂停。记录返回的 `projectId` 和 `revision`。
3. 向 `effect_edit_batch` 提交下面的请求，先验证草稿，再将 `dryRun` 改为 `false` 提交。使用回执里的新修订号继续编辑。

```json
{
  "projectId": "<projectId>",
  "expectedRevision": "<revision>",
  "dryRun": true,
  "operations": [
    {"op": "add_emitter", "type": "particle_emitter", "name": "Spark"}
  ]
}
```

4. 用 `effect_preview` 提交 `{"projectId":"<projectId>","action":"seek","time":32}`。调用 `effect_view` 设置相机，如 `{"projectId":"<projectId>","yaw":35,"pitch":22,"zoom":8}`。用 `photon_screenshot` 提交 `{"region":"scene","projectId":"<projectId>","maxSize":960}` 读取渲染结果。
5. `effect_save` 写入 `demo/spark.fxproj`。`effect_export` 指定 `kind=definition` 或 `kind=pack`，路径分别为 `demo/spark.fx` 和 `demo/spark.fxpack`。`effect_open` 重新打开可编辑工程。输出都相对于游戏目录下的 `photon-mcp/`，替换现有文件需要 `overwrite=true`。
6. `effect_close` 使用最新的 `expectedRevision`；丢弃未保存编辑还需要 `discardUnsaved=true`。完成后调用 `photon_exit_control_mode`。

## 能力边界

| 工具 | 原生 Photon 行为 |
| --- | --- |
| `effect_capabilities`、`effect_state` | 查看能力、由本服务创建或打开的标签、对象 ID、原生 SNBT、修订、历史和预览时钟 |
| `effect_create`、`effect_open`、`effect_close` | 管理独立的嵌入式编辑器标签。每个实例最多 16 个工程 |
| `effect_edit_batch`、`effect_history` | 添加粒子、拖尾、光束或空节点，重命名、变换、替换对象和移除。一次最多 256 个操作，保留 32 次 MCP 撤销记录 |
| `effect_animation_state`、`effect_animation_edit`、`effect_animation_control` | 读取整条时间轴、替换时间轴 SNBT、插入时间，使用 `controllerId` 和 `runtimeId` 控制 `project_test` |
| `effect_preview`、`effect_view`、`effect_view_state` | 播放、暂停、停止、整刻定位、段落跳转与排队，选择标签和调整显示。定位范围为 0 到 12000 刻 |
| `effect_save`、`effect_export` | 原生工程、定义文件和资源包导出 |
| `effect_resources`、`effect_resource_read`、`effect_resource_write` | 列出工作区文件，读取复合 NBT，写入 `.nbt` 或 `.snbt`，校验回读结果 |
| `effect_texture_import`、`effect_resource_audit` | 导入最多 4096×4096 的 PNG 并注册纹理，或按声明顺序计算工作区文件长度和 SHA-256 |

另外 8 个 `photon_*` 工具用于会话、世界状态和截图。每次命令携带实例标识，替换进程后通过 `photon_status` 核对并显式选择 `candidate.instanceId`，再重新进入控制模式。浏览器跨来源调用会被拒绝；同机进程属于同一信任边界。相机和时间轴的变化留在对应游戏实例。截图由游戏帧缓冲区提供。

## 旧扩展协议

旧项目已经提供 `effect_*` 后端时，仅设置 `MC_MCP_PORT` 指向该项目。桥将使用旧的绑定协议、编辑器截图、模型工程和命名动画参数。此模式按旧后端实际能力工作。`PHOTON_MCP_PORT` 优先选择独立原生服务。桥在服务之间切换时需要重新启动。`scripts/effects` 下的参考工程探针使用旧扩展的资源 ID，资源文件由相应项目提供。

## 从源码构建

在仓库根目录使用 Java 25、Node.js 20+、npm 和 Gradle wrapper。Windows 使用 `gradlew.bat`。

```sh
./gradlew jar checkBridge probeBridge packageConsumerBridge
```

产物为 `build/libs/photon-mcp-1.0.0.jar` 和 `build/consumer-bridge/dist/cli.js`。后者可以单独复制并改名为 `photon-mcp.mjs`。工具发现检查通过 stdio 运行。实际客户端启动后，可以在 `bridge` 目录运行 `npm run check:runtime`。在已授权的测试世界中，`npm run check:authoring` 创建独立示例目录，验证编辑事务、过期修订、撤销重做、时间轴、场景 PNG、保存重开、导出和越界拒绝，并关闭本次探针创建的标签。

## 来源和许可

独立游戏适配器为本项目实现。桥保留 [langyo/minecraft-mod-mcp](https://github.com/langyo/minecraft-mod-mcp) 的本机连接协议及后续扩展；原始基础提交为 `50e059dccb09a9e23b91833ffdbf42efd97fa6e6`。随仓库附带 [MIT](LICENSE-MIT)、[Apache-2.0](LICENSE-APACHE) 和 [CC0](LICENSE-CC0) 许可文本。Photon、LDLib2 与 KilaGraph 按各自许可提供。
