<!--
DeepAgent 基础 system prompt（容器外置挂载件 /app/deepagent-prompt.md，新会话生效）。

公开仓不提供提示词正文。正文由内部交付制品在打包时注入，或由运行时按以下候选顺序加载：
  1) $CWD/deepagent-prompt.md
  2) $CWD/config/deepagent-prompt.md
  3) $FRAMEWORK_DIR/deepagent-prompt.md
  4) jar 内置 classpath:deepagent-prompt.md
  5) 代码内置默认 prompt

运维可在交付环境按需热更本文件；若本文件为空（仅注释/空白），运行时将跳过并回退到下一候选来源。
-->
