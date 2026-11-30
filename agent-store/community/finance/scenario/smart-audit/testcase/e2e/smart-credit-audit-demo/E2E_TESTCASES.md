# smart-credit-audit-demo E2E 测试用例归档

> 自动生成于 2026-09-14，用例名提取自测试源文件（describe > it）。

## e2e/7-step-flow/step-1/01-layout.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-001 | 步骤1.1：页面整体布局结构验证 |
| E2E-002 | 应该验证视口尺寸符合最小要求（≥1280x720） |
| E2E-003 | 应该验证顶部导航栏高度为64px且固定定位 |
| E2E-004 | 应该验证左侧导���栏宽度为256px且固定定位 |
| E2E-005 | 应该验证主内容区宽度为calc(100vw - 256px) |
| E2E-006 | 应该验证主内容区可垂直滚动 |
| E2E-007 | 应该验证整体布局无横向滚动条（在1920px视口下） |
| E2E-008 | 应该验证主内容区背景色为gray-50（#f9fafb） |
| E2E-009 | 应该验证顶部导航栏不随页面滚动消失 |

## e2e/7-step-flow/step-1/02-header-navigation.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-010 | 步骤1.2：顶部导航栏详细验证 |
| E2E-011 | 应该验证导航栏容器属性（高度、背景色、边框、阴影） |
| E2E-012 | 应该验证系统名称文本和样式 |
| E2E-013 | 应该验证消息通知图标显示正确 |
| E2E-014 | 应该验证消息通知角标显示数字 |
| E2E-015 | 应该验证用户头像图标显示 |
| E2E-016 | 应该验证角色名称显示 |
| E2E-017 | 应该验证下拉箭头显示 |
| E2E-018 | 应该验证用户菜单区域悬停效果 |
| E2E-019 | 应该验证点击用户菜单后显示下拉菜单 |
| E2E-020 | 应该验证角色切换菜单显示4个角色选项 |
| E2E-021 | 应该验证当前角色带有勾选标记 |
| E2E-022 | 应该验证当前角色高亮显示（蓝色背景） |
| E2E-023 | 应该验证退出登录菜单项显示为红色 |
| E2E-024 | 应该验证退出登录菜单项悬停效果（浅红色背景） |
| E2E-025 | 应该验证导航栏使用flex布局且两端对齐 |

## e2e/7-step-flow/step-1/03-sidebar-navigation.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-026 | 步骤1.3：左侧导航栏详细验证 |
| E2E-027 | 应该验证侧边栏容器属性（宽度、背景色、边框） |
| E2E-028 | 应该验证侧边栏高度为calc(100vh - 64px) |
| E2E-029 | 应该验证显示6个菜单项 |
| E2E-030 | 应该验证菜单项文本内容正确 |
| E2E-031 | 应该验证每个菜单项都有图标 |
| E2E-032 | 应该验证 |
| E2E-033 | 应该验证当前选中项文字颜色为白色 |
| E2E-034 | 应该验证未选中菜单项文字颜色为灰色 |
| E2E-035 | 应该验证菜单项悬停效果（背景变化） |
| E2E-036 | 应该验证菜单项高度为48px |

## e2e/7-step-flow/step-1/04-main-content.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-037 | 步骤1.4：主内容区详细规格验证 |
| E2E-038 | 应该验证主内容区容器宽度为calc(100vw - 256px) |
| E2E-039 | 应该验证主内容区高度为calc(100vh - 64px) |
| E2E-040 | 应该验证主内容区padding为32px |
| E2E-041 | 应该验证主内容区背景色为gray-50（#f9fafb） |
| E2E-042 | 应该验证页面标题 |
| E2E-043 | 应该验证页面标题样式（24px, bold, gray-900） |

## e2e/7-step-flow/step-1/05-stat-cards.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-044 | 步骤1.5：功能卡片区域详细规格验证 |
| E2E-045 | 应该验证卡片容器为grid布局，4列等宽 |
| E2E-046 | 应该验证卡片容器gap为24px |
| E2E-047 | 应该显示4个功能卡片 |
| E2E-048 | 应该验证每个卡片高度为160px |
| E2E-049 | 应该验证卡片圆角为12px（rounded-xl） |
| E2E-050 | 应该验证卡片背景为白色 |
| E2E-051 | 应该验证卡片有阴影效果 |
| E2E-052 | 应该验证第1个卡片：材料上传录入（客户经理，1件） |
| E2E-053 | 应该验证第2个卡片：材料录入审核（录审专员，2件） |
| E2E-054 | 应该验证第3个卡片：信贷业务审批（审批专家，2件） |
| E2E-055 | 应该验证第4个卡片：规则配置管理（业务专家，132条） |
| E2E-056 | 应该验证卡片悬停时上移2px |
| E2E-057 | 应该验证卡片悬停时阴影加深 |

## e2e/7-step-flow/step-1/06-table-container.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-058 | 步骤1.6：最近申请列表容器验证 |
| E2E-059 | 应该验证列表标题 |
| E2E-060 | 应该验证列表标题样式（18px, 600字重, gray-900） |
| E2E-061 | 应该验证搜索框存在且placeholder正确 |
| E2E-062 | 应该验证筛选下拉框存在 |
| E2E-063 | 应该验证记录总数显示 |
| E2E-064 | 应该验证表格容器底部间距正确 |
| E2E-065 | 应该验证搜索和筛选栏布局为flex |
| E2E-066 | 应该验证搜索框宽度合理（约320px） |
| E2E-067 | 应该验证筛选下拉框宽度合理（约160px） |

## e2e/7-step-flow/step-1/07-table-structure.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-068 | 步骤1 - 表格结构验证 |
| E2E-069 | 7.1 验证表格容器属性 |
| E2E-070 | 7.2 验证表格边框和圆角 |
| E2E-071 | 7.3 验证表头背景色和高度 |
| E2E-072 | 7.4 验证表头列数和列名 |
| E2E-073 | 7.5 验证表头单元格样式 |
| E2E-074 | 7.6 验证表头底部边框 |
| E2E-075 | 7.7 验证数据行高度 |
| E2E-076 | 7.8 验证数据行底部边框 |
| E2E-077 | 7.9 验证数据单元格padding |
| E2E-078 | 7.10 验证申请编号列样式 |
| E2E-079 | 7.11 验证申请金额列样式 |
| E2E-080 | 7.12 验证更新时间列样式 |
| E2E-081 | 7.13 验证状态徽章容器样式 |
| E2E-082 | 7.14 验证 |
| E2E-083 | 7.15 验证 |
| E2E-084 | 7.16 验证[进入]按钮样式 |
| E2E-085 | 7.17 验证[查看]按钮样式 |
| E2E-086 | 7.18 验证操作列居中对齐 |

## e2e/7-step-flow/step-1/08-table-data.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-087 | 步骤1 - 表格数据验证 |
| E2E-088 | 8.1 验证表格总记录数为10条 |
| E2E-089 | 8.2 验证ABC行高亮背景色 |
| E2E-090 | 8.3 验证ABC行完整数据 |
| E2E-091 | 8.4 验证ABC行左侧指示器 |
| E2E-092 | 8.5 验证所有10条记录的申请编号 |
| E2E-093 | 8.6 验证所有10条记录的申请人姓名 |
| E2E-094 | 8.7 验证金额格式（千分位+两位小数） |
| E2E-095 | 8.8 验证时间格式（MM-DD HH:mm） |
| E2E-096 | 8.9 验证状态徽章颜色映射 |
| E2E-097 | 8.10 验证已完成申请显示[查看]按钮 |
| E2E-098 | 8.11 验证ABC行悬停效果（变为deeper yellow） |

## e2e/7-step-flow/step-1/09-pagination.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-099 | 步骤1 - 分页控件验证 |
| E2E-100 | 9.1 验证分页容器布局 |
| E2E-101 | 9.2 验证分页按钮组存在 |
| E2E-102 | 9.3 验证分页按钮尺寸和样式 |
| E2E-103 | 9.4 验证当前页码按钮高亮显示 |
| E2E-104 | 9.5 验证页码显示逻辑 |
| E2E-105 | 9.6 验证第一页时上一页按钮禁用 |
| E2E-106 | 9.7 验证下一页和末页按钮可点击 |
| E2E-107 | 9.8 验证每页条数选择器 |

## e2e/7-step-flow/step-1/10-interactions.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-108 | 步骤1 - 交互和导航验证 |
| E2E-109 | 10.1 验证搜索功能 |
| E2E-110 | 10.2 验证搜索清除功能 |
| E2E-111 | 10.3 验证状态筛选功能 |
| E2E-112 | 10.4 验证表格行悬停效果（普通行） |
| E2E-113 | 10.5 验证表格行悬停效果（ABC高亮行） |
| E2E-114 | 10.6 验证点击ABC[进入]按钮跳转 |
| E2E-115 | 10.7 验证跳转后页面加载成功 |

## e2e/7-step-flow/step-1-dashboard-review.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-116 | 步骤1：录审专员查看工作台并进入审核 |
| E2E-117 | 1.1 验证页面整体布局结构 |
| E2E-118 | 2.1 验证系统名称显示 |
| E2E-119 | 2.2 验证用户角色显示 |
| E2E-120 | 2.3 验证角色切换下拉菜单 |
| E2E-121 | 3.1 验证4个功能卡片显示 |
| E2E-122 | 4.1 验证列表标题和搜索栏 |
| E2E-123 | 4.2 验证表头显示 |
| E2E-124 | 4.3 验证显示数据记录 |
| E2E-125 | 5.1 验证ABC行数据完整性 |
| E2E-126 | 5.2 验证ABC行高亮效果 |
| E2E-127 | 6.1 验证搜索功能 |
| E2E-128 | 7.1 点击ABC行进入材料审核页面 |
| E2E-129 | 8.1 完整流程：查看工作台 → 进入审核 |

## e2e/7-step-flow/step-2-highlight-interaction.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-130 | 步骤2 - 材料录入审核页面 - 点击联动高亮 |
| E2E-131 | 1. 点击 |
| E2E-132 | 2. 点击 |
| E2E-133 | 3. 点击账号字段应高亮第1页 |
| E2E-134 | 4. 点击编号字段应高亮第1页 |
| E2E-135 | 5. 切换字段时高亮应正确更新 |
| E2E-136 | 6. 验证第1页的滚动行为 |
| E2E-137 | 7. 验证hover效果 |
| E2E-138 | 8. 验证所有可点击字段都有正确的data-testid |
| E2E-139 | 9. 验证高亮矩形在正确的SVG容器中渲染 |
| E2E-140 | 10. 验证点击币种字段高亮 |
| E2E-141 | 11. 验证快速切换多个字段 |
| E2E-142 | 12. 验证高亮矩形的尺寸合理 |

## e2e/7-step-flow/step-2-material-review-page.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-143 | 步骤2：进入材料录入审核页面 |
| E2E-144 | 2.1 验证URL和面包屑导航 |
| E2E-145 | 2.2 验证页面整体布局（三栏） |
| E2E-146 | 2.3 验证左栏进度条和材料导航 |
| E2E-147 | 2.4 验证银行流水为当前高亮项 |
| E2E-148 | 2.5 验证其他材料为已通过状态 |
| E2E-149 | 2.6 验证中栏源文档预览区工具栏 |
| E2E-150 | 2.7 验证3页银行流水文档显示 |
| E2E-151 | 2.8 验证第2、3页红色高亮 |
| E2E-152 | 2.9 验证右栏Tab标签 |
| E2E-153 | 2.10 验证录入解析结果内容 |
| E2E-154 | 2.11 验证交易明细数据样例 |
| E2E-155 | 2.12 验证工资收入高亮（第2页） |
| E2E-156 | 2.13 验证确认按钮初始状态 |
| E2E-157 | 2.14 验证底部操作栏步骤状态 |
| E2E-158 | 2.15 验证底部操作按钮初始状态 |
| E2E-159 | 2.16 验证页面加载性能 |

## e2e/credit-approval/action-bar.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-160 | ActionBar - 底部操作栏 |
| E2E-161 | should display action bar at bottom of page |
| E2E-162 | should display AI recommendation text |
| E2E-163 | should display three action buttons |
| E2E-164 | should show AI recommendation badge on reject button when there are exceptions |
| E2E-165 | should show warning on approve button when there are exceptions |
| E2E-166 | should handle reject button click |
| E2E-167 | should handle approve button click when there are exceptions |
| E2E-168 | should handle adjust button click |
| E2E-169 | should remain visible when scrolling page |
| E2E-170 | should have correct height |
| E2E-171 | should have correct z-index for proper layering |
| E2E-172 | should be keyboard accessible |
| E2E-173 | should display correct button colors based on state |
| E2E-174 | should have white background and border |
| E2E-175 | ActionBar - 不同异常状态 |
| E2E-176 | should display approve recommendation when no exceptions |

## e2e/credit-approval/application-summary.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-177 | Application Summary - E2E |
| E2E-178 | should display all applicant information fields |
| E2E-179 | should format amount with thousand separators |
| E2E-180 | should display loan term in months format |
| E2E-181 | should have proper card layout and styling |
| E2E-182 | should be responsive on different screen sizes |

## e2e/credit-approval/full-workflow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-183 | Complete Credit Approval Workflow - Demo Steps 9-10 |
| E2E-184 | 演示步骤9-10：从首页进入审批页 → 查看规则 → 做出拒绝决定 |
| E2E-185 | 风险覆盖流程：有异常时强制通过需要填写覆盖理由 |
| E2E-186 | 页面滚动时操作栏保持固定 |
| E2E-187 | 可以打开操作记录侧边栏查看历史 |
| E2E-188 | 在不同屏幕尺寸下正常显示 - 响应式布局 |
| E2E-189 | 调整额度流程（可选功能） |
| E2E-190 | 键盘导航和无障碍访问 |
| E2E-191 | Data Consistency Across Pages |
| E2E-192 | 申请数据在不同页面保持一致 |
| E2E-193 | Error Handling and Edge Cases |
| E2E-194 | 无网络连接时显示错误提示 |
| E2E-195 | 不存在的申请编号显示404 |

## e2e/credit-approval/helpers-test.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-196 | E2E测试辅助工具验证 |
| E2E-197 | 测试数据验证 |
| E2E-198 | should have correct applicant information |
| E2E-199 | should have correct rule judgment data |
| E2E-200 | should have correct material review data |
| E2E-201 | should have correct approval result data |
| E2E-202 | should have correct role data |
| E2E-203 | should have correct rule details |
| E2E-204 | should have correct adjustment data |
| E2E-205 | should have correct override data |
| E2E-206 | 路由常量验证 |
| E2E-207 | should have correct route paths |
| E2E-208 | should generate dynamic routes correctly |
| E2E-209 | 选择器常量验证 |
| E2E-210 | should have common selectors |
| E2E-211 | should have approval page selectors |
| E2E-212 | should have dialog selectors |
| E2E-213 | 超时配置验证 |
| E2E-214 | should have correct timeout values |
| E2E-215 | timeouts should be in ascending order |
| E2E-216 | Page Object 创建验证 |
| E2E-217 | should create CreditApprovalPage instance directly |
| E2E-218 | should create CreditApprovalPage instance via factory function |
| E2E-219 | should have all required locators defined |
| E2E-220 | should have all required methods defined |
| E2E-221 | 方法返回值验证 |
| E2E-222 | getRuleItem should return a Locator |
| E2E-223 | getMaterialItem should return a Locator |
| E2E-224 | 数据一致性验证 |
| E2E-225 | passed rules count should match rules array length |
| E2E-226 | exception rules count should match rules array length |
| E2E-227 | total rules should equal passed plus exceptions |
| E2E-228 | adjusted amount should be less than original amount |
| E2E-229 | 类型安全验证 |
| E2E-230 | test data should be readonly |
| E2E-231 | routes should be readonly |
| E2E-232 | selectors should be readonly |
| E2E-233 | timeouts should be readonly |
| E2E-234 | 使用示例验证 |
| E2E-235 | should demonstrate basic usage pattern |
| E2E-236 | should demonstrate data access pattern |
| E2E-237 | should demonstrate method chaining pattern |

## e2e/credit-approval/layout.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-238 | Credit Approval Page - Layout |
| E2E-239 | should display page title and breadcrumb navigation |
| E2E-240 | should display application summary section |
| E2E-241 | should display rule judgment results section with summary |
| E2E-242 | should display exception rules section (default expanded) |
| E2E-243 | should display passed rules section (default collapsed) |
| E2E-244 | should display material review summary section |
| E2E-245 | should display fixed bottom action bar |
| E2E-246 | should keep action bar visible when scrolling |
| E2E-247 | should have proper page structure with pb-24 for action bar clearance |
| E2E-248 | should display operation log button in breadcrumb |

## e2e/credit-approval/material-summary.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-249 | Credit Approval Page - Material Summary |
| E2E-250 | should display material summary section title |
| E2E-251 | should display reviewer information |
| E2E-252 | should display review completion time |
| E2E-253 | should display total materials passed count |
| E2E-254 | should display all 4 category cards |
| E2E-255 | should display category pass count for each category |
| E2E-256 | should display reviewer name in each category card |
| E2E-257 | should display material items with check icons |
| E2E-258 | should display review time for each material |
| E2E-259 | should display summary for each material |
| E2E-260 | should have responsive grid layout classes |
| E2E-261 | should apply compact card styling to category cards |
| E2E-262 | should display check mark icons for passed materials |
| E2E-263 | should display category title with correct styling |
| E2E-264 | should display reviewer label with correct styling |
| E2E-265 | should display material names with correct styling |
| E2E-266 | should display summary text with correct styling |
| E2E-267 | should maintain layout on medium viewport (2 columns) |
| E2E-268 | should maintain layout on small viewport (1 column) |
| E2E-269 | should display section with proper container styling |
| E2E-270 | should display all materials in correct order within categories |
| E2E-271 | should separate time and summary with middle dot |
| E2E-272 | should display consistent spacing between cards |

## e2e/credit-approval/reject-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-273 | Credit Approval - Reject Flow |
| E2E-274 | should open reject dialog when clicking reject button |
| E2E-275 | should display AI-generated rejection reason with badge |
| E2E-276 | should display applicant information and amount |
| E2E-277 | should allow editing AI-generated content when checkbox is checked |
| E2E-278 | should submit rejection and show success message |
| E2E-279 | should return to homepage after approval completion |

## e2e/credit-approval/risk-override-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-280 | Risk Override Flow - 风险覆盖流程 |
| E2E-281 | should open risk override dialog when clicking approve button with exceptions |
| E2E-282 | should display exception list in risk override dialog |
| E2E-283 | should require override reason before submission |
| E2E-284 | should allow submission after filling override reason |
| E2E-285 | should display warning message about operation logging |
| E2E-286 | should allow canceling the risk override |
| E2E-287 | should clear error message when typing in textarea |
| E2E-288 | should not open dialog when approving application with no exceptions |
| E2E-289 | should display all exception details correctly |

## e2e/credit-approval/usage-examples.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-290 | 示例: 基本使用模式 |
| E2E-291 | 导航到信贷审批页面并验证基本信息 |
| E2E-292 | 示例: 规则判定验证 |
| E2E-293 | 展开并验证通过的规则列表 |
| E2E-294 | 展开并验证例外规则列表 |
| E2E-295 | 示例: 拒绝申请流程 |
| E2E-296 | 使用快捷方法拒绝申请 |
| E2E-297 | 使用分步方法拒绝申请 |
| E2E-298 | 示例: 调整额度流程 |
| E2E-299 | 调整申请额度 |
| E2E-300 | 示例: 通过申请流程 |
| E2E-301 | 直接通过申请 |
| E2E-302 | 示例: 风险覆盖流程 |
| E2E-303 | 覆盖例外规则并通过申请 |
| E2E-304 | 示例: 对话框操作 |
| E2E-305 | 取消拒绝操作 |
| E2E-306 | 关闭拒绝对话框 |
| E2E-307 | 示例: 表单验证 |
| E2E-308 | 验证必填字段 |
| E2E-309 | 示例: 测试数据使用 |
| E2E-310 | 使用预定义的测试数据 |
| E2E-311 | 示例: 调试技巧 |
| E2E-312 | 在关键步骤截图 |
| E2E-313 | 示例: 链式操作模式 |
| E2E-314 | 完整的审批流程 |

## e2e/dashboard/application-list.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-315 | Dashboard Application List |
| E2E-316 | should display application list table with headers |
| E2E-317 | should display 10 application records |
| E2E-318 | should highlight ABC record with yellow background |
| E2E-319 | should display correct data for ABC record |
| E2E-320 | should navigate to detail page when clicking view button |
| E2E-321 | should filter by application status |
| E2E-322 | should search by applicant name |
| E2E-323 | should search by application number |
| E2E-324 | should display pagination controls |
| E2E-325 | should format amount with thousand separator |
| E2E-326 | should display status badges with correct colors |
| E2E-327 | should sort applications by submit time (newest first) |
| E2E-328 | should show empty state when no results found |
| E2E-329 | should clear search when clicking clear button |

## e2e/dashboard/stat-cards.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-330 | Dashboard Stat Cards |
| E2E-331 | 应该显示4个功能统计卡片 |
| E2E-332 | 应该显示正确的统计数据 |
| E2E-333 | 点击卡片应该跳转到对应页面 |
| E2E-334 | 卡片应该具有悬停效果 |

## e2e/demo-flow/7-step-complete-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-335 | 完整演示流程：7步闭环 |
| E2E-336 | 完整演示流程 - 从审核到打回到补件 |
| E2E-337 | 材料上传页面验证 |
| E2E-338 | 数据一致性检查 |
| E2E-339 | 性能和用户体验 |
| E2E-340 | 页面加载性能 |
| E2E-341 | 角色切换响应时间 |

## e2e/demo-flow/act1-new-application-and-review.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-342 | Act 1: New Application and Material Review - Complete Flow |
| E2E-343 | should complete full workflow from new application to material review and update |
| E2E-344 | should maintain data consistency across page transitions |
| E2E-345 | should handle material category expansion/collapse |
| E2E-346 | should maintain tab selection when switching materials |
| E2E-347 | should show correct validation summary statistics |
| E2E-348 | should display responsive three-column layout |
| E2E-349 | Act 1: Error Handling and Edge Cases |
| E2E-350 | should handle missing material gracefully |
| E2E-351 | should prevent submission when validation fails |
| E2E-352 | should show file upload progress indicator |

## e2e/demo-flow/complete-demo-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-353 | 完整演示流程：7步闭环 |
| E2E-354 | 应完成从打回到补件再到二次审核通过的完整流程 |
| E2E-355 | 应记录所有操作历史 |
| E2E-356 | 演示流程：角色权限 |
| E2E-357 | 客户经理不应能审核材料 |
| E2E-358 | 录审专员应能审核但不能审批 |
| E2E-359 | 演示流程：数据一致性 |
| E2E-360 | 申请编号应在所有页面保持一致 |
| E2E-361 | 申请人信息应跨页面一致 |

## e2e/demo-flow/complete-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-362 | 完整演示流程：材料打回与补件（7步闭环） |
| E2E-363 | 应该完成从打回到补件再到二次审核通过的完整流程 |
| E2E-364 | 应该记录所有操作历史 |

## e2e/design-verification.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-365 | 设计优化验证 |
| E2E-366 | 首页 - 验证页面加载和标题 |
| E2E-367 | Header - 验证导航栏样式 |
| E2E-368 | 字体系统 - 验证 Inter 字体加载 |
| E2E-369 | 统计卡片 - 验证样式和配色 |
| E2E-370 | 配色方案 - 验证主色调应用 |
| E2E-371 | 深色模式 - 验证主题切换支持 |
| E2E-372 | 响应式布局 - 验证移动端适配 |
| E2E-373 | 侧边栏 - 验证导航菜单 |
| E2E-374 | 角色切换器 - 验证功能存在 |
| E2E-375 | 通知系统 - 验证通知按钮 |
| E2E-376 | 性能 - 验证页面加载性能 |
| E2E-377 | 可访问性 - 验证页面结构 |
| E2E-378 | 颜色对比度 - 验证文本可读性 |
| E2E-379 | 设计优化截图对比 |
| E2E-380 | 首页截图 - 完整页面 |
| E2E-381 | 首页截图 - 视口区域 |
| E2E-382 | Header 截图 |
| E2E-383 | 统计卡片截图 |
| E2E-384 | 移动端截图 - 小屏幕 |
| E2E-385 | 平板截图 - 中等屏幕 |
| E2E-386 | 交互测试 |
| E2E-387 | 统计卡片 Hover 效果 |
| E2E-388 | 角色切换器交互 |

## e2e/homepage-design-spec.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-389 | 首页设计规范验证 |
| E2E-390 | 应该显示完整的标题区 |
| E2E-391 | 应该显示四个能力卡片 |
| E2E-392 | 每个能力卡片应该显示核心数据 |
| E2E-393 | 每个能力卡片应该显示场景描述 |
| E2E-394 | 每个能力卡片应该显示技术标签 |
| E2E-395 | 应该显示工作台卡片区 |
| E2E-396 | 能力卡片应该有悬停效果 |
| E2E-397 | 响应式布局 - 桌面端应该横排显示 |
| E2E-398 | 响应式布局 - 移动端应该堆叠显示 |
| E2E-399 | 四大能力内容详细验证 |
| E2E-400 | 录审一体卡片应该显示完整内容 |
| E2E-401 | 智能解析卡片应该显示完整内容 |
| E2E-402 | 智能审核卡片应该显示完整内容 |
| E2E-403 | 规则提取卡片应该显示完整内容 |
| E2E-404 | 响应式布局详细测试 |
| E2E-405 | 桌面端 1440px - 四卡横排 |
| E2E-406 | 平板端 768px - 两卡换行 |
| E2E-407 | 移动端 375px - 单列堆叠 |
| E2E-408 | 交互效果测试 |
| E2E-409 | 能力卡片悬停应该触发视觉反馈 |
| E2E-410 | 工作台卡片悬停应该触发视觉反馈 |
| E2E-411 | 页面结构完整性 |
| E2E-412 | 应该按正确顺序渲染所有区域 |
| E2E-413 | 所有必需的文本内容应该存在 |
| E2E-414 | 所有图标应该正确渲染 |
| E2E-415 | 性能和加载 |
| E2E-416 | 页面应该快速加载所有内容 |
| E2E-417 | 页面应该正确处理网络空闲状态 |

## e2e/homepage-visual-regression.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-418 | 首页视觉回归测试 |
| E2E-419 | 桌面端完整页面快照 - 1440x900 |
| E2E-420 | 平板端完整页面快照 - 768x1024 |
| E2E-421 | 移动端完整页面快照 - 375x812 |
| E2E-422 | 能力卡片区域快照 |
| E2E-423 | 单个能力卡片快照 - 录审一体 |
| E2E-424 | 单个能力卡片快照 - 智能解析 |
| E2E-425 | 单个能力卡片快照 - 智能审核 |
| E2E-426 | 单个能力卡片快照 - 规则提取 |
| E2E-427 | 能力卡片悬停状态快照 - 录审一体 |
| E2E-428 | 能力卡片悬停状态快照 - 智能解析 |
| E2E-429 | 标题区域快照 |
| E2E-430 | 系统管理员徽章快照 |
| E2E-431 | 工作台卡片区域快照 |
| E2E-432 | 响应式布局快照对比 |
| E2E-433 | 响应式快照 - ${viewport.name} (${viewport.width}x${viewport.height}) |
| E2E-434 | 组件交互状态快照 |
| E2E-435 | 所有能力卡片同时悬停 - 视觉对比 |
| E2E-436 | 工作台卡片悬停状态 |
| E2E-437 | 深色模式快照（如果支持） |
| E2E-438 | 桌面端深色模式完整页面 |
| E2E-439 | 能力卡片区域深色模式 |
| E2E-440 | 滚动状态快照 |
| E2E-441 | 页面中部滚动位置 |
| E2E-442 | 页面底部滚动位置 |

## e2e/homepage-visual.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-443 | Homepage - Visual Regression |
| E2E-444 | should match navigation header snapshot |
| E2E-445 | should match title section snapshot |
| E2E-446 | should match flow highlights snapshot |
| E2E-447 | should match system cards snapshot - all |
| E2E-448 | should match system cards snapshot - frontend |

## e2e/homepage.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-449 | Homepage |
| E2E-450 | should display navigation header |
| E2E-451 | should display main title and subtitle |
| E2E-452 | should display all tabs |
| E2E-453 | should display flow highlights section |
| E2E-454 | should display all 5 system cards by default |
| E2E-455 | should filter cards when clicking frontend tab |
| E2E-456 | should filter cards when clicking midend tab |
| E2E-457 | should filter cards when clicking backend tab |
| E2E-458 | disabled card should show  |
| E2E-459 | enabled card should show  |
| E2E-460 | Homepage - Responsive Design |
| E2E-461 | should display correctly on mobile (375px) |
| E2E-462 | should display correctly on tablet (768px) |
| E2E-463 | should display correctly on desktop (1440px) |
| E2E-464 | Homepage - Accessibility |
| E2E-465 | should be keyboard navigable |
| E2E-466 | should have correct ARIA labels |

## e2e/material-review/document-preview.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-467 | Document Preview - Material Review |
| E2E-468 | should display source document preview area |
| E2E-469 | should preview bank statement images |
| E2E-470 | should display all 3 pages of bank statement |
| E2E-471 | should navigate through pages |
| E2E-472 | should zoom in and out |
| E2E-473 | should respect zoom limits |
| E2E-474 | should fit to window |
| E2E-475 | should rotate image |
| E2E-476 | should scroll current page into view when navigating |
| E2E-477 | should support keyboard navigation |
| E2E-478 | should support keyboard zoom shortcuts |
| E2E-479 | should highlight bad case pages with orange border and warning icon |
| E2E-480 | should auto-scroll to problematic page when switching to validation tab |
| E2E-481 | should load images from Supabase storage |
| E2E-482 | should show loading state while images are loading |
| E2E-483 | should handle image load errors gracefully |
| E2E-484 | should maintain zoom level when switching pages |
| E2E-485 | should display document preview in material review layout |
| E2E-486 | should show update material button when validation fails |
| E2E-487 | should not show update material button when validation passes |

## e2e/material-review/layout.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-488 | 材料录入审核页面 - 布局 |
| E2E-489 | 应该显示材料审核页面基本布局 |
| E2E-490 | 应该显示材料分类和进度 |
| E2E-491 | 应该显示源文档预览区域 |
| E2E-492 | 应该可以在Tab之间切换 |
| E2E-493 | 应该显示面包屑导航 |

## e2e/material-review/material-sidebar.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-494 | 材料审核页 - 左侧导航栏（4类11种） |
| E2E-495 | 验证4个材料分类显示 |
| E2E-496 | 验证分类折叠/展开功能 |
| E2E-497 | 验证 |
| E2E-498 | 验证材料状态图标 - 已通过（✅） |
| E2E-499 | 验证材料状态图标 - 待审核（○） |
| E2E-500 | 验证基础身份类包含3种材料 |
| E2E-501 | 验证还款能力类包含5种材料 |
| E2E-502 | 验证信用历史类包含1种材料 |
| E2E-503 | 验证业务申请类包含2种材料 |
| E2E-504 | 验证银行流水默认选中并高亮 |
| E2E-505 | 验证点击材料切换中栏和右栏内容 |
| E2E-506 | 验证材料名称显示正确 |
| E2E-507 | 验证折叠图标旋转动画 |
| E2E-508 | 验证进度显示与材料状态一致 |
| E2E-509 | 验证材料点击响应速度 |
| E2E-510 | 验证所有11种材料都有唯一的data-testid |
| E2E-511 | 验证导航栏宽度固定为240px |
| E2E-512 | 验证导航栏可滚动（当内容超出时） |

## e2e/material-review/ocr-results.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-513 | OCR Parsing Results Tab |
| E2E-514 | should display OCR parsing results tab by default |
| E2E-515 | should display account information fields |
| E2E-516 | should display transaction table with correct headers |
| E2E-517 | should display transaction data for page 1 |
| E2E-518 | should display page selector with 3 pages |
| E2E-519 | should highlight current page button |
| E2E-520 | should navigate to page 2 and display its data |
| E2E-521 | should navigate through all 3 pages |
| E2E-522 | should display confirm parsing results button |
| E2E-523 | should switch to validation tab after confirming parsing results |
| E2E-524 | should scroll to page 1 when OCR tab is selected |
| E2E-525 | should display all page sections in scrollable view |
| E2E-526 | should display basic info section for each page |
| E2E-527 | should format currency amounts with 2 decimal places |
| E2E-528 | should display period information |
| E2E-529 | should highlight field on document preview when clicked |
| E2E-530 | should pass field coordinates when field is clicked |
| E2E-531 | OCR Results Tab - Error Handling |
| E2E-532 | should show error message when OCR data is missing |
| E2E-533 | OCR Results Tab - Accessibility |
| E2E-534 | should have accessible page navigation |
| E2E-535 | should have accessible table |
| E2E-536 | should have proper ARIA labels |

## e2e/material-review/page-integration.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-537 | Material Review Page - Integration |
| E2E-538 | should display three-column layout correctly |
| E2E-539 | should display tabs in correct order (校验结论 first, 解析结果 second) |
| E2E-540 | should default to 校验结论 tab |
| E2E-541 | should switch tabs correctly |
| E2E-542 | should sync material selection across all three columns |
| E2E-543 | should show validation failures in 校验结论 tab |
| E2E-544 | should highlight document pages with validation errors |
| E2E-545 | should show  |
| E2E-546 | should open update material dialog when clicking 更新材料 |
| E2E-547 | should navigate between materials in sidebar |
| E2E-548 | should maintain tab selection when switching materials |
| E2E-549 | should show progress indicator in sidebar |
| E2E-550 | should display material categories correctly |
| E2E-551 | should expand/collapse material categories |
| E2E-552 | should display correct status icons for materials |
| E2E-553 | should have responsive layout with correct column widths |

## e2e/material-review/tab-order-verification.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-554 | Material Review Page - Tab Order (Quick Verification) |
| E2E-555 | tabs are in correct order and validation tab is default |
| E2E-556 | can switch between tabs |

## e2e/material-review/update-material-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-557 | Material Update Flow - Bad Case to Good Case |
| E2E-558 | should show bad case initially with validation failure |
| E2E-559 | should show error pages with orange border for bad case |
| E2E-560 | should open update dialog when clicking update button |
| E2E-561 | should switch to good case after uploading files |
| E2E-562 | complete flow: bad case -> update -> good case |

## e2e/material-review/validation-conclusion.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-563 | 材料完整性校验结论 Tab |
| E2E-564 | 应该在确认OCR后自动切换到校验结论Tab |
| E2E-565 | 应该显示校验摘要 |
| E2E-566 | 应该显示失败项的详细信息 |
| E2E-567 | 应该显示通过项的成功状态 |
| E2E-568 | 应该打开打回补件对话框并显示AI生成的原因 |
| E2E-569 | 应该允许编辑AI生成的打回原因 |
| E2E-570 | 应该在确认打回后跳转到工作台 |
| E2E-571 | 应该在点击取消后关闭对话框 |
| E2E-572 | 应该在全部通过时显示 |

## e2e/material-upload/upload-page.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-573 | 材料上传录入页面 |
| E2E-574 | 应该显示补件原因和上传区域 |
| E2E-575 | 应该支持文件上传功能 |
| E2E-576 | 应该显示上传进度 |
| E2E-577 | 应该支持多文件上传 |
| E2E-578 | 应该支持预览上传的文件 |
| E2E-579 | 应该支持删除已上传的文件 |
| E2E-580 | 应该在至少上传1个文件后启用提交按钮 |
| E2E-581 | 应该成功提交补件 |
| E2E-582 | 应该显示文件格式和大小限制提示 |
| E2E-583 | 应该显示提交人和提交时间 |

## e2e/new-application/new-application-page.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-584 | 新建贷款申请页 |
| E2E-585 | 应正确展示页面标题和基本布局 |
| E2E-586 | 应正确展示申请人基本信息（9个字段） |
| E2E-587 | 应按4类分组展示申请材料（11种） |
| E2E-588 | 应正确展示材料状态标识 |
| E2E-589 | 应正确展示征信授权确认复选框 |
| E2E-590 | 征信授权复选框应可勾选和取消 |
| E2E-591 | 未勾选授权时提交按钮应禁用 |
| E2E-592 | 勾选授权后提交按钮应启用 |
| E2E-593 | 应展示取消和提交按钮 |
| E2E-594 | 点击取消按钮应返回首页 |
| E2E-595 | 完整提交流程：勾选授权→提交→跳转到材料审核页 |
| E2E-596 | 材料卡片应显示缩略图占位符 |

## e2e/notifications.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-597 | Notification System |
| E2E-598 | should display notification badge with count |
| E2E-599 | should show notifications when clicking bell icon |
| E2E-600 | should mark notification as read when clicked |
| E2E-601 | should mark all notifications as read |
| E2E-602 | should remove notification when clicking X button |
| E2E-603 | should show different notifications for different roles |
| E2E-604 | should trigger notification on role switch |
| E2E-605 | should display empty state when no notifications |
| E2E-606 | should navigate to link when notification has link |

## e2e/operation-log/sidebar.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-607 | Operation Log Sidebar |
| E2E-608 | should display operation log sidebar |
| E2E-609 | should close sidebar when close button clicked |
| E2E-610 | should display complete operation trail for demo application |
| E2E-611 | should display operation details with role and content |
| E2E-612 | should support scrolling for long operation lists |
| E2E-613 | should display logs in reverse chronological order |
| E2E-614 | should remain open when clicking inside sidebar |
| E2E-615 | should close when clicking overlay |

## e2e/role-switching.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-616 | Role Switching |
| E2E-617 | should display default user (RFV - Reviewer) |
| E2E-618 | should open role switcher dropdown |
| E2E-619 | should switch to MJU (Account Manager) |
| E2E-620 | should switch to YHN (Approver) |
| E2E-621 | should switch to 员工甲 (Rule Manager) |
| E2E-622 | should persist role after page reload |
| E2E-623 | should display check mark on current role |
| E2E-624 | should display notification badge |
| E2E-625 | should display all sidebar menu items |
| E2E-626 | should navigate to different pages |
| E2E-627 | should highlight active menu item |

## e2e/rule-configuration/complete-flow.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-628 | 规则配置管理 - 完整演示流程 |
| E2E-629 | 业务专家上传政策文件并启用规则 |
| E2E-630 | 测试规则勾选联动功能 |
| E2E-631 | 测试展开/折叠功能 |
| E2E-632 | 测试重新上传功能 |
| E2E-633 | 测试不同政策文件选择 |
| E2E-634 | 测试页面导航元素 |
| E2E-635 | 测试单个规则勾选不影响其他审核要点 |
| E2E-636 | 测试取消按钮功能 |
| E2E-637 | 测试文件名正确显示 |

## e2e/step-1-dashboard-review.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-638 | 步骤1：录审专员查看工作台并进入审核 |
| E2E-639 | 1.1 验证页面整体布局结构 |
| E2E-640 | 2.1 验证顶部导航栏系统名称 |
| E2E-641 | 2.2 验证消息通知图标和角标 |
| E2E-642 | 2.3 验证用户头像和角色显示 |
| E2E-643 | 2.4 验证角色切换下拉菜单 |
| E2E-644 | 3.1 验证4个功能卡片布局和内容 |
| E2E-645 | 3.2 验证卡片悬停效果 |
| E2E-646 | 4.1 验证列表标题和搜索栏 |
| E2E-647 | 4.2 验证表头8列显示 |
| E2E-648 | 4.3 验证显示10条数据记录 |
| E2E-649 | 5.1 验证ABC行高亮显示和完整数据 |
| E2E-650 | 5.2 验证ABC行背景高亮（黄色） |
| E2E-651 | 6.1 验证至少包含规定的申请人 |
| E2E-652 | 6.2 验证金额千分位格式化 |
| E2E-653 | 6.3 验证状态徽章显示 |
| E2E-654 | 7.1 验证分页控件显示 |
| E2E-655 | 8.1 验证表格行悬停效果 |
| E2E-656 | 8.2 验证按钮悬停效果 |
| E2E-657 | 9.1 点击ABC行[进入]按钮跳转到材料审核页面 |
| E2E-658 | 10.1 验证搜索框功能 |
| E2E-659 | 11.1 验证在推荐分辨率下布局正常 |
| E2E-660 | 12.1 完整流程：查看工作台 → 点击ABC → 进入审核 |

## e2e/update-material-dialog.spec.ts

| 用例 ID | 用例名称 |
|---|---|
| E2E-661 | Update Material Dialog - Complete Workflow |
| E2E-662 | should display rejection reason on upload page |
| E2E-663 | should open update material dialog when clicking update button |
| E2E-664 | should show file upload area in dialog |
| E2E-665 | should display selected files in dialog |
| E2E-666 | should enable confirm button only when files are selected |
| E2E-667 | CRITICAL: should update all panels after successful upload |
| E2E-668 | should allow user to remove selected files |
| E2E-669 | should close dialog when clicking cancel |
| E2E-670 | should show loading state during upload |
| E2E-671 | Material Review Page - After Upload |
| E2E-672 | should display updated validation results after upload |

共 672 条用例，49 个测试文件。
