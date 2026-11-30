---
name: venue-entry
description: 场地组合服务入口规则示例，组织推荐、重推荐、筛选与资源筹划
---

# 入口规则

本文件是 AgentRule 到入口 Skill 的迁移示例，不是完整业务资产包。
部署前需提供下面四个业务 Skill 和宿主授权的 operation。

1. 首次推荐：读取 `option_recommend_skill/SKILL.md`，调用其授权推荐操作。
2. 用户提出换一批或修改偏好：读取 `interact_venue_rec_skill/SKILL.md`，按其中的业务规则处理筛选。
3. 用户选择方案或提供时长：读取 `option_select_skill/SKILL.md`。只基于当前会话已经确认的方案和时长继续处理；缺少信息使用原生 ask_user。
4. 方案和时长确定后：读取 `resource_planning_skill/SKILL.md`，先查询容量，再按真实结果判断资源缺口。
   需要分配工时或预订时，先以精确参数调用 confirm_action，再调用同参数业务工具。
5. 用户否认当前选择时重新筛选；明确取消整个办理时使用 cancel_skill，不把“重选”当“取消”。
6. ask_user 得到回复不代表预订成功；方案归属、时长限制和操作状态以授权业务操作的校验结果为准。

使用宿主公布的 operation 和 arguments，不传入自造 adapter、intent 或后台参数。
后台 payload、参与者标识和内部绑定参数不属于模型输入输出；无需从结果中复制到下游 arguments。
取消不会回滚已经发生的业务，容量等敏感结果不得自行复述。
