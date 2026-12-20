# EAVPlayer 部署手册（本机标准部署过程）

本文档描述把 `server` 部署到本机 `/mnt/shared/deploy/` 的**标准过程**，与同目录下
`memorymcp`、`updater-server` 两个项目保持同一套惯例：

- 产物：单个 fat jar（`<name>-all.jar`）
- 运行时数据：部署目录下的 `data/`（**不入库 git**）
- 服务托管：**systemd user 单元**（`~/.config/systemd/user/<name>.service`）
- 配置：`~/.config/<name>/`（权限 600，密钥/口令不进单元文件）
- 部署元数据：部署目录下 `deployment.json`（600）
- 升级留痕：部署目录下 `backups/`

## 0. 本项目当前部署实例

| 项 | 值 |
|---|---|
| 部署目录 | `/mnt/shared/deploy/eavplayer/` |
| 产物 | `eavplayer-all.jar` |
| 端口 | **39571**（选定前已确认无人监听；非常用端口） |
| 数据目录 | `/mnt/shared/deploy/eavplayer/data/`（media/、master.key、library.json） |
| 配置文件 | `~/.config/eavplayer/env`（600：端口/数据目录/登录口令） |
| 服务单元 | `eavplayer.service`（systemd user） |
| 日志 | `journalctl --user -u eavplayer -f` |
| 公网映射 | `https://eavplayer.ntutn.top/`（本机隧道，供安卓端开发访问） |

> ⚠️ `data/master.key` 是服务端主密钥，丢失则库里所有 content key 无法解封；
> `library.json` 记录每个文件的 wrappedKey。两者必须一起备份，且备份同样要保密。

## 1. 构建产物

```bash
cd /path/to/EAVPlayer
./gradlew :server:shadowJar          # 产出 server/build/libs/eavplayer-all.jar
```

## 2. 目录与配置（首次部署）

```bash
# 2.1 部署目录
mkdir -p /mnt/shared/deploy/eavplayer/{data,backups}

# 2.2 配置（密钥材料放这里，不放单元文件）
mkdir -p ~/.config/eavplayer
cat > ~/.config/eavplayer/env <<'EOF'
EAV_PORT=39571
EAV_DATA_DIR=/mnt/shared/deploy/eavplayer/data
EAV_PASSWORD=<换成随机口令>
EOF
chmod 600 ~/.config/eavplayer/env
```

服务端只认三个环境变量：`EAV_PORT`（默认 8080）、`EAV_DATA_DIR`（默认 `./data`）、
`EAV_PASSWORD`（默认 `changeme`，**部署时必须改掉**）。

## 3. 服务单元

`~/.config/systemd/user/eavplayer.service`：

```ini
[Unit]
Description=EAV encrypted media player server
StartLimitIntervalSec=0

[Service]
Type=exec
WorkingDirectory=/mnt/shared/deploy/eavplayer
ExecStartPre=/usr/bin/mountpoint -q /mnt/shared
EnvironmentFile=/home/zero/.config/eavplayer/env
ExecStart=/usr/lib/jvm/java-21-openjdk-amd64/bin/java -jar /mnt/shared/deploy/eavplayer/eavplayer-all.jar
Restart=on-failure
RestartSec=5
TimeoutStopSec=30
UMask=0077
NoNewPrivileges=true
PrivateTmp=true

[Install]
WantedBy=default.target
```

要点（与同目录其他项目一致）：
- `ExecStartPre=mountpoint`：`/mnt/shared` 是外挂盘，没挂上就不启动，避免在错误位置初始化 `data/`；
- `EnvironmentFile` 隔离敏感配置，单元文件本身不含口令；
- `UMask=0077` + `PrivateTmp` + `NoNewPrivileges`：数据文件仅属主可读。

## 4. 部署 / 启动 / 验证

```bash
# 4.1 更新产物（升级时先见 §5）
cp server/build/libs/eavplayer-all.jar /mnt/shared/deploy/eavplayer/eavplayer-all.jar

# 4.2 启用服务
systemctl --user daemon-reload
systemctl --user enable --now eavplayer

# 4.3 验证
systemctl --user status eavplayer --no-pager
curl -s -X POST http://127.0.0.1:39571/api/auth/login \
     -H 'Content-Type: application/json' \
     -d '{"password":"<EAV_PASSWORD>"}'          # 应返回 {"token":...}
journalctl --user -u eavplayer -n 50 --no-pager
```

客户端访问地址：
- **公网（推荐，安卓真机/开发用）**：`https://eavplayer.ntutn.top/`（本机端口映射隧道，隧道进程需保持运行）
- 局域网：`http://192.168.5.42:39571`
- 本机模拟器：`http://10.0.2.2:39571`

## 5. 升级与回滚

```bash
DEPLOY=/mnt/shared/deploy/eavplayer
STAMP=$(date -u +%Y%m%dT%H%M%SZ)

# 5.1 备份当前产物（数据目录按需单独备份，见 §0 警告）
cp "$DEPLOY/eavplayer-all.jar" "$DEPLOY/backups/eavplayer-all.jar.$STAMP"

# 5.2 构建并覆盖产物，重启
./gradlew :server:shadowJar
cp server/build/libs/eavplayer-all.jar "$DEPLOY/eavplayer-all.jar"
systemctl --user restart eavplayer

# 5.3 验证失败 → 回滚
cp "$DEPLOY/backups/eavplayer-all.jar.$STAMP" "$DEPLOY/eavplayer-all.jar"
systemctl --user restart eavplayer
```

## 6. 部署元数据（惯例：`deployment.json`）

每次部署后更新 `deployment.json`（权限 600），记录可追溯信息：

```json
{
  "deployedAt": "<ISO8601 UTC>",
  "artifactSha256": "<jar 的 sha256>",
  "sourceHead": "<git commit>",
  "workingTreeDirty": false,
  "unit": "eavplayer.service",
  "port": 39571,
  "configFile": "/home/zero/.config/eavplayer/env",
  "dataDir": "/mnt/shared/deploy/eavplayer/data",
  "rollbackBackup": "<最近一次 backups/ 路径，无则 null>"
}
```

生成命令：

```bash
sha256sum /mnt/shared/deploy/eavplayer/eavplayer-all.jar
git rev-parse HEAD
```

## 7. 卸载

```bash
systemctl --user disable --now eavplayer
rm ~/.config/systemd/user/eavplayer.service
systemctl --user daemon-reload
# 数据保留：mv /mnt/shared/deploy/eavplayer /mnt/shared/deploy/eavplayer.removed-$(date +%Y%m%d)
```
