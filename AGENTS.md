# 协作约定

## Git 工作区

- GitHub 仓库为 `gengwenguan/ai-control-agent`。
- MI6 LinuxDeploy 的 `/home/android/work/ai-control-agent` 是维护者的提交工作区。
  本地负责编辑、构建和验证；用户要求提交时，将核对后的改动同步到 MI6，
  在 MI6 创建提交并推送 GitHub，再让本地从 `origin` 拉取。
- 关联个人 GitHub 项目 `camera-hub`、`libmaix` 同样遵循本地编辑验证、
  MI6 对应仓库提交推送、本地从远端拉取的流程；本地不直接 commit/push。
  构建镜像不作为提交仓库，跨仓同步仍分别核对分支与文件清单。
- 提交、推送前检查两端状态和分支，避免覆盖其他人的未提交改动。
  按明确的文件清单同步，删除文件也须逐项核对；不复制 `.git`、缓存、设备数据或本地配置。
- 提交沿用 MI6 维护者身份；仓库未配置身份时，在提交命令环境中传入
  `GIT_AUTHOR_NAME`、`GIT_AUTHOR_EMAIL` 和对应的 `GIT_COMMITTER_*`，不修改全局 Git 配置。
- MI6 的 SSH 连接复用现有授权，真实设备地址和密钥不写入源码、文档或示例。
  本地可通过 MI6 的 SSH 凭据访问 GitHub，命令见 `docs/development.md`。
- 公开历史从当前源码的一次初始提交开始。旧 Git 历史与原始运行资料只保存在仓库外私有归档。
  后续维护保留正常提交历史，不重复初始化或强制推送。

## 验证与资料

- 使用 JDK 17 和 Android SDK Platform 35；基础检查见 `docs/development.md`。
- API 和设备能力变更同步 OpenAPI 与手机 / TV AI 指南。
- 原始截图、日志、报告和中间产物保存在仓库外。只提交经过脱敏的文档示例。
- HTTP 9080 当前没有内置鉴权，不能把系统授权当作调用者认证。
