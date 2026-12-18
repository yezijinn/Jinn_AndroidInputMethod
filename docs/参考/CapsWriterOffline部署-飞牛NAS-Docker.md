# CapsWriter Offline 部署契约（飞牛 NAS Docker）

> 作者自用的语音听写后端部署。本机输入法不含识别数据，需用户自行部署服务端。
> 路径中 `<user>` / `<lan-host>` / `<客户端目录>` 为泛指，按实际替换。

## 1. 目标

飞牛 NAS 跑 CapsWriter Offline 服务端：Docker 镜像 `lindozy/python3.11:latest`、模型 SenseVoice-Small ONNX、CPU 推理、端口 `6016`；Windows 客户端经 WebSocket 连接；容器自动重启 + NAS 开机恢复。不用飞牛商店 Python，也不用普通 `python:3.11` 镜像。

## 2. 目录结构

```text
/vol1/1000/docker/capswriter/
├── app/                      # CapsWriter 源码（start_server.py / config_server.py / core/ 等）
├── models/SenseVoice-Small/Sensevoice-Small-ONNX/   # 注意 Sensevoice 的 v 小写
│   ├── SenseVoice-Encoder.fp16.onnx
│   ├── SenseVoice-CTC.fp16.onnx
│   └── tokenizer.bpe.model
├── Dockerfile
└── docker-compose.yml
```

模型目录大小写必须正确：`SenseVoice-Small/Sensevoice-Small-ONNX/`。

## 3. 服务端配置

`app/config_server.py`：`model_type = 'sensevoice'`（原 `qwen_asr`），`addr = '0.0.0.0'`，`port = '6016'`。

```bash
sed -i "s/model_type = 'qwen_asr'/model_type = 'sensevoice'/" app/config_server.py
grep "model_type =" app/config_server.py
```

## 4. Dockerfile

```dockerfile
FROM lindozy/python3.11:latest
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends \
        ffmpeg libsndfile1 portaudio19-dev && rm -rf /var/lib/apt/lists/*
RUN pip install --no-cache-dir \
    sherpa-onnx numpy gguf rich websockets watchdog pypinyin \
    pystray Pillow markdown tkhtmlview colorama psutil pyperclip \
    onnxruntime sentencepiece soundfile
EXPOSE 6016
CMD ["python", "start_server.py"]
```

依赖分工：`sherpa-onnx` 识别引擎、`onnxruntime` 跑 ONNX、`sentencepiece` 分词、`soundfile` 读音频、`rich`/`websockets`/`watchdog` 服务组件、`ffmpeg`/`libsndfile1`/`portaudio19-dev` 系统音频依赖。不要装 `onnxruntime-directml`（NAS 用 CPU）。

## 5. docker-compose.yml

```yaml
services:
  capswriter:
    build: { context: ., dockerfile: Dockerfile }
    image: capswriter:latest
    container_name: capswriter
    restart: unless-stopped
    ports: ["6016:6016"]
    volumes:
      - /vol1/1000/docker/capswriter/app:/app
      - /vol1/1000/docker/capswriter/models:/app/models
    working_dir: /app
    environment: { TZ: Asia/Tokyo }
```

`/app` 映射源码、`/app/models` 映射模型；`restart: unless-stopped` 负责异常退出与 Docker 重启恢复。Dockerfile 已设启动命令，Compose 不写 `command`；不用 `sleep infinity` 或手动进容器启动。

## 6. 构建与启动

```bash
ssh <user>@<lan-host>
cd /vol1/1000/docker/capswriter
HOME=/vol1/1000/docker/capswriter docker compose build --no-cache
HOME=/vol1/1000/docker/capswriter docker compose up -d
docker ps -a --filter name=capswriter
```

构建时必须临时设 `HOME=/vol1/1000/docker/capswriter`：飞牛用户默认 HOME 可能不存在或不可写，否则报 `mkdir /home/<user>: permission denied`。成功显示 `✔ capswriter:latest Built`；容器应为 `Up ...`，若 `Restarting (1)` 立即查日志。可先 `export HOME=/vol1/1000/docker/capswriter`。

## 7. 检查模型路径与日志

```bash
docker exec capswriter find /app/models/SenseVoice-Small -maxdepth 2 -type f
docker logs --tail 100 capswriter
docker logs -f capswriter        # Ctrl+C 只退日志，不停容器
```

三文件都在 `/app/models/SenseVoice-Small/Sensevoice-Small-ONNX/`（缺这层则找不到模型）。成功日志：

```text
CapsWriter Offline Server
绑定的服务地址：0.0.0.0:6016
模型文件检查通过 (sensevoice)
开始服务
```

## 8. Windows 客户端配置

客户端目录含 `config_client.py` 与 `start_client.exe`（须同目录）。把 `config_client.py` 的 `addr = '127.0.0.1'` 改为 NAS 实际 IP：

```python
class ClientConfig:
    addr = '<lan-host>'
    port = '6016'
```

不填 `127.0.0.1`（那是 Windows 本机）。连接地址 `ws://<lan-host>:6016`。先测端口：

```powershell
Test-NetConnection <lan-host> -Port 6016   # TcpTestSucceeded : True
```

双击 `start_client.exe` 测试；改配置后须先退出客户端再重启才生效。

## 9. 自测标准

服务端日志出现 `客户端已连接`，识别时依次出现「模型输出 / 片段拼接 / 格式化后」三行；客户端显示 `已连接服务端: ws://<lan-host>:6016` 与识别结果。链路：`Windows 客户端 → NAS:6016 → CapsWriter Docker → SenseVoice ONNX → CPU 识别`。

## 10. 开机自启

- 服务端：Compose 保留 `restart: unless-stopped`，飞牛 Docker 界面「开机自启」也打开。验证：`docker restart capswriter` 日志重现「模型文件检查通过 / 开始服务」；整机 `sudo reboot` 后 `docker ps --filter name=capswriter` 为 `Up`。
- 客户端：用「任务计划程序」（`taskschd.msc`）→「创建任务」（非「创建基本任务」）：
  - 常规：名称 `CapsWriter Client`；「仅当用户登录时运行」；勾「隐藏」；非必要不勾「最高权限」。
  - 触发器：登录时 → 选当前用户。
  - 操作：程序 `<客户端目录>\start_client.exe`；「起始于」填**目录**（非 exe，否则找不到 `config_client.py`）。
  - 条件/设置：笔记本可取消「仅交流电源时启动」；建议勾「允许按需运行」「失败后重新启动」（间隔 1 分钟、3 次）。
- 测试：任务右键「运行」→ 无命令行窗口、快捷键正常、连上 NAS；`shutdown /r /t 0` 重启后应自动后台启动。

## 11. 故障排查

| 现象 | 处理 |
|---|---|
| `mkdir /home/<user>: permission denied` | 构建加 `HOME=/vol1/1000/docker/capswriter`；不要创建 `/home/<user>` 或改系统权限 |
| `ModuleNotFoundError` | 改 Dockerfile 后重建镜像，别进容器临时 pip install |
| `No module named 'onnxruntime'` / `'soundfile'` | 确认 Dockerfile 含对应 pip 包；`soundfile` 还需 `libsndfile1`；重建 |
| 模型检查失败 | `docker exec capswriter find /app/models -maxdepth 5 -type f`，确认三文件在 `Sensevoice-Small-ONNX/` 下 |
| 容器一直重启 | `docker logs --tail 200 capswriter` 查依赖/路径/配置 |
| Windows 无法连接 | 确认容器 `Up`、日志监听 `0.0.0.0:6016`、端口映射 `6016:6016`、客户端地址为 `<lan-host>`、NAS 防火墙放行 TCP 6016 |
| 客户端连不上 | 核对 `config_client.py` 的 `addr` 为 NAS IP；`Test-NetConnection` 应为 True |
| 找不到配置文件 | 任务计划程序「起始于」填目录 |
| 开机没启动 | 查任务「上次运行结果」与「历史记录」；触发器须为「登录时」 |
| 出现命令行窗口 | 任务用 `start_client.exe`；常规选项卡勾「隐藏」 |
| 改配置没生效 | 先退出客户端再重启；确认两文件同目录且程序读外部配置 |

## 12. 日常维护

```bash
docker ps --filter name=capswriter
docker logs --tail 100 capswriter
docker restart capswriter
cd /vol1/1000/docker/capswriter
HOME=/vol1/1000/docker/capswriter docker compose build --no-cache && \
HOME=/vol1/1000/docker/capswriter docker compose up -d   # 改 Dockerfile/依赖后重建
```

模型在 NAS 独立目录，重建镜像不删模型文件。
