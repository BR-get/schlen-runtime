# schlen-runtime

Schlen Terminal 的计算环境管理、QEMU/PRoot 启动、凭据存储与原生 PTY 库。

## 模块

| 模块 | 职责 |
|---|---|
| `runtime` | 实例管理、会话、镜像源与运行时服务 |
| `runtime-qemu` | QEMU 会话管理与 guest 控制 |
| `native-runtime` | PTY JNI、PRoot loader 与 talloc 兼容层 |
| `credential-store` | AndroidKeyStore 凭据存储 |

## 子模块与同级依赖

- `third_party/proot` -> `BR-get/proot`（`schlen/main`）
- `third_party/talloc` -> `BR-get/talloc`（`schlen/main`）
- 同级目录需要 `schlen-runtime-api` 与 `schlen-agent`（Gradle composite `includeBuild`）

```powershell
git submodule update --init --recursive
.\gradlew.bat :runtime:compileDebugKotlin :runtime-qemu:compileDebugKotlin :native-runtime:compileDebugKotlin :credential-store:compileDebugKotlin --offline --console=plain
```

## 许可证

首方代码采用 Apache-2.0。随附的 QEMU 二进制、PRoot 与 talloc 遵循各自许可证，详见 `LICENSE`、`LICENSES/`、`REUSE.toml` 与 `THIRD_PARTY_NOTICES.md`。
