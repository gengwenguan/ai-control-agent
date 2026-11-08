# 贡献指南

欢迎补充设备兼容性反馈、部署文档、问题复现和功能修复。
先阅读 [README](README.md)、[整体架构](docs/architecture.md) 和
[开发指南](docs/development.md)，确认改动属于 Android 执行端的职责。

## 提交问题

通过 [GitHub Issues](https://github.com/gengwenguan/ai-control-agent/issues) 说明：

- APK 版本、Android 版本 / API、设备型号，以及普通 App 或 `adb_shell` 模式。
- 预期行为、实际行为、可复现的操作步骤。
- 是否连接无障碍、授权截图、配置电池优化豁免；问题是否只在后台或重启后出现。
- 脱敏后的错误响应、必要状态字段与日志。

不要在公开问题中粘贴可访问的设备地址、认证信息或包含用户信息的截图和日志。
涉及可被利用的安全问题时按 [安全说明](SECURITY.md) 私下报告。

## 提交改动

1. 在自己的开发分支完成一个职责清楚的改动，并说明问题及改动后的行为。
2. 修改协议时同步 OpenAPI、手机 / TV 指南和能力说明；修改部署时同步示例命令。
3. 运行与改动相关的现有检查，在提交说明中记录命令、结果和未验证的设备范围。
4. 提交前检查 diff，确认没有 SDK 本地配置、签名文件、录屏或个人运行日志。
5. 通过托管平台提交合并请求，并附必要的复现或实机验证信息。

基础检查：

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
python3 tools/check_docs.py
python3 tests/integration/tv_deploy.py
```

Web 交互修改还应运行开发指南中的手机 / TV 本地 Web 集成检查。
控制后端、捕获和系统权限修改需要补充相关实机验证；文档修改重点检查链接与命令是否准确。
无需为只改变文案的改动增加镜像实现的测试。

当前项目许可证仍待维护者确定；公开接受代码贡献前应先完成许可证与贡献授权约定。

维护者的本地编辑、MI6 提交推送、本地拉取流程见
[开发指南](docs/development.md#维护者的-git-提交流程)；其他贡献者可在自己的克隆中提交。
