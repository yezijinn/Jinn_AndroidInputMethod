# CapsWriter Offline 在飞牛 NAS Docker 上的部署方法

> 作者自用的语音听写后端部署指南。本机输入法不含识别数据，需用户自行部署服务端。
> 路径中的 `<user>` / `<lan-host>` / `<客户端目录>` 均为泛指，按实际替换。

## 一、部署目标

在飞牛 NAS 上运行 CapsWriter Offline 服务端：Docker 基础镜像 `lindozy/python3.11:latest`、语音模型 SenseVoice-Small ONNX、CPU 推理、服务端口 `6016`；Windows 客户端经 WebSocket 连接；容器支持自动重启与 NAS 开机恢复。不要用飞牛商店的 Python，也不要用普通 `python:3.11` 镜像。

## 二、目录结构

```text
/vol1/1000/docker/capswriter/
├── app/                      # CapsWriter 源码（start_server.py / config_server.py / core/ / requirements-server.txt 等）
├── models/
│   └── SenseVoice-Small/
│       └── Sensevoice-Small-ONNX/   # 注意 Sensevoice 的 v 小写
│           ├── SenseVoice-Encoder.fp16.onnx
│           ├── SenseVoice-CTC.fp16.onnx
│           └── tokenizer.bpe.model
├── Dockerfile
└── docker-compose.yml
```

模型目录大小写必须正确：`SenseVoice-Small/Sensevoice-Small-ONNX/`。

## 三、修改服务端模型配置

编辑 `app/config_server.py`，把 `model_type = 'qwen_asr'` 改为 `model_type = 'sensevoice'`：

```bash
cd /vol1/1000/docker/capswriter
sed -i "s/model_type = 'qwen_asr'/model_type = 'sensevoice'/" app/config_server.py
grep "model_type =" app/config_server.py   # 应显示 model_type = 'sensevoice'
```

地址和端口保持 `addr = '0.0.0.0'`、`port = '6016'`。

## 四、Dockerfile

```dockerfile
FROM lindozy/python3.11:latest

WORKDIR /app

RUN apt-get update && \
    apt-get install -y --no-install-recommends \
        ffmpeg \
        libsndfile1 \
        portaudio19-dev \
    && rm -rf /var/lib/apt/lists/*

RUN pip install --no-cache-dir \
    sherpa-onnx numpy gguf rich websockets watchdog pypinyin \
    pystray Pillow markdown tkhtmlview colorama psutil pyperclip \
    onnxruntime sentencepiece soundfile

EXPOSE 6016

CMD ["python", "start_server.py"]
```

依赖分工：`sherpa-onnx` 识别引擎、`onnxruntime` 跑 SenseVoice ONNX、`sentencepiece` 分词、`soundfile` 读音频、`rich`/`websockets`/`watchdog` 等服务组件、`ffmpeg`/`libsndfile1`/`portaudio19-dev` 系统音频依赖。不要装 `onnxruntime-directml`，NAS 用 CPU 推理。

## 五、docker-compose.yml

```yaml
services:
  capswriter:
    build:
      context: .
      dockerfile: Dockerfile
    image: capswriter:latest
    container_name: capswriter
    restart: unless-stopped
    ports:
      - "6016:6016"
    volumes:
      - /vol1/1000/docker/capswriter/app:/app
      - /vol1/1000/docker/capswriter/models:/app/models
    working_dir: /app
    environment:
      TZ: Asia/Tokyo
```

`/app` 映射源码、`/app/models` 映射模型；`restart: unless-stopped` 负责异常退出与 Docker 重启后的恢复。Dockerfile 已设启动命令，Compose 不用再写 `command`；不要用 `sleep infinity` 或手动进容器启动。

## 六、构建与启动

```bash
ssh <user>@<lan-host>
cd /vol1/1000/docker/capswriter
HOME=/vol1/1000/docker/capswriter docker compose build --no-cache
HOME=/vol1/1000/docker/capswriter docker compose up -d
docker ps -a --filter name=capswriter
```

构建时必须临时设 `HOME=/vol1/1000/docker/capswriter`：飞牛用户默认 HOME 可能是 `/home/<user>`（不存在或不可写），否则报 `mkdir /home/<user>: permission denied`。成功后显示 `✔ capswriter:latest Built`；容器状态应为 `Up ...`，若为 `Restarting (1)` 立即查日志。可在 SSH 会话先 `export HOME=/vol1/1000/docker/capswriter` 以免每次重复。

## 七、检查模型路径与日志

```bash
docker exec capswriter find /app/models/SenseVoice-Small -maxdepth 2 -type f
docker logs --tail 100 capswriter
docker logs -f capswriter        # 持续查看；Ctrl+C 只退出日志，不停容器
```

应看到三个 ONNX/tokenizer 文件都在 `/app/models/SenseVoice-Small/Sensevoice-Small-ONNX/`（缺这一层则服务找不到模型）。启动成功日志：

```text
CapsWriter Offline Server
绑定的服务地址：0.0.0.0:6016
模型文件检查通过 (sensevoice)
开始服务
```

## 八、Windows 客户端配置

客户端目录含 `config_client.py` 与 `start_client.exe`（须同目录；若程序已打包且不读外部配置，用项目提供的配置方式重新生成客户端）。把 `config_client.py` 里 `addr = '127.0.0.1'` 改为 NAS 实际 IP：

```python
class ClientConfig:
    addr = '<lan-host>'
    port = '6016'
```

不要填 `127.0.0.1`（那是 Windows 本机，服务在 NAS 上）。连接地址 `ws://<lan-host>:6016`。先测端口：

```powershell
Test-NetConnection <lan-host> -Port 6016   # TcpTestSucceeded : True
```

双击 `start_client.exe` 或 `Set-Location "<客户端目录>"; .\start_client.exe` 手动测试，确认能识别后再设开机自启。改配置后须先退出客户端再重启才生效。

## 九、自测标准

服务端日志出现 `客户端已连接`，识别时依次出现「模型输出 / 片段拼接 / 格式化后」三行；Windows 客户端显示 `已连接服务端: ws://<lan-host>:6016` 与识别结果。链路：`Windows 客户端 → NAS:6016 → CapsWriter Docker → SenseVoice ONNX → CPU 识别`。

## 十、开机自动启动

服务端：Compose 保留 `restart: unless-stopped`，飞牛 Docker 界面的「开机自启」开关也建议打开。验证：`docker restart capswriter` 后日志重新出现「模型文件检查通过 / 开始服务」；整机验证用 `sudo reboot`，重启后 `docker ps --filter name=capswriter` 应为 `Up`。

客户端：用「任务计划程序」（`taskschd.msc`）→「创建任务」，不用「创建基本任务」：
- 常规：名称 `CapsWriter Client`；选「仅当用户登录时运行」（保证托盘图标与快捷键在当前桌面会话正常）；勾选「隐藏」；非必要不勾「使用最高权限运行」。
- 触发器：新建 → 开始任务选「登录时」→ 选当前用户。
- 操作：新建 →「启动程序」；程序或脚本 `<客户端目录>\start_client.exe`；「起始于」`<客户端目录>`（必须填目录而非 exe，否则找不到 `config_client.py`）。
- 条件/设置：笔记本可取消「仅交流电源时启动」；建议勾「允许按需运行」「失败后重新启动」，重试间隔 1 分钟、次数 3 次。

测试：任务右键「运行」→ 无命令行窗口、快捷键正常、连上 NAS 且日志出现「客户端已连接」；再 `shutdown /r /t 0` 重启，登录后客户端应自动后台启动（有托盘图标可在通知区域查看）。

## 十一、故障排查

| 现象 | 处理 |
|---|---|
| `mkdir /home/<user>: permission denied` | 用 `HOME=/vol1/1000/docker/capswriter docker compose build --no-cache`；不要创建 `/home/<user>` 或改系统权限 |
| `ModuleNotFoundError` | 改 Dockerfile 后重建镜像，别进容器临时 pip install；依赖固化在 `capswriter:latest` |
| `No module named 'onnxruntime'` / `'soundfile'` | 确认 Dockerfile 含对应 pip 包；`soundfile` 还需系统依赖 `libsndfile1`；重建 |
| 日志显示模型检查失败 | `docker exec capswriter find /app/models -maxdepth 5 -type f`，确认三文件在 `Sensevoice-Small-ONNX/` 下 |
| 容器一直重启 | `docker logs --tail 200 capswriter` 查依赖/路径/配置；不要反复手动 `python start_server.py` |
| Windows 无法连接 | 确认容器 `Up`、日志监听 `0.0.0.0:6016`、端口映射 `6016:6016`、客户端地址为 `<lan-host>`、NAS 防火墙放行 TCP 6016 |
| 客户端启动但连不上 | 核对 `config_client.py` 的 `addr` 是 NAS IP；`Test-NetConnection <lan-host> -Port 6016` 应为 True |
| 客户端找不到配置文件 | 任务计划程序「起始于」填 `<客户端目录>`，不要填 exe 路径 |
| 开机没启动 | 查任务「上次运行结果」与「历史记录」；触发器须为「登录时」而非「启动时」 |
| 出现命令行窗口 | 任务用 `start_client.exe` 而非 `python start_client.py`；常规选项卡勾「隐藏」 |
| 改配置没生效 | 先退出客户端再重启；确认 `config_client.py` 与 `start_client.exe` 同目录且程序实际读外部配置 |

## 十二、日常维护

```bash
docker ps --filter name=capswriter          # 状态
docker logs --tail 100 capswriter           # 日志
docker restart capswriter                   # 重启
cd /vol1/1000/docker/capswriter
HOME=/vol1/1000/docker/capswriter docker compose build --no-cache && \
HOME=/vol1/1000/docker/capswriter docker compose up -d   # 改 Dockerfile/依赖后重建
```

模型在 NAS 独立目录 `/vol1/1000/docker/capswriter/models/`，重建镜像不会删除模型文件。
