# DA 场景资产目录

每个场景一个子目录，形态对齐 EDP：

```text
scenarios/
  <场景名>/
    governance/
      actrule.yaml        # 场景级权限资产（与框架级合并取严：deny > ask > allow）
```

装配语义：宿主启动时扫描本目录下各场景的 `governance/actrule.yaml`，与框架级
`engine/src/main/resources/governance/actrule.yaml` 合并取严后产出
`DeepAgentConfig.permissions` 快照（FEAT-040 范式）。
