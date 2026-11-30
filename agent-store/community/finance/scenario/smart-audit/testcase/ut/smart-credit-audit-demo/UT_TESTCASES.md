# smart-credit-audit-demo 单元测试用例归档

> 自动生成于 2026-09-14，用例名提取自测试源文件（describe > it）。

## app/rule-configuration/page.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-001 | RuleConfigurationPage > should render page header with title |
| UT-002 | RuleConfigurationPage > should render page header with notification and user info |
| UT-003 | RuleConfigurationPage > should render breadcrumb navigation |
| UT-004 | RuleConfigurationPage > should render PolicyFileUpload component |
| UT-005 | RuleConfigurationPage > should not render AuditPointsList before parsing |
| UT-006 | RuleConfigurationPage > should show AuditPointsList after parsing completes |
| UT-007 | RuleConfigurationPage > should show success dialog after enabling rules |
| UT-008 | RuleConfigurationPage > should close success dialog when close button is clicked |
| UT-009 | RuleConfigurationPage > should calculate enabled audit points and rules correctly |
| UT-010 | RuleConfigurationPage > should have correct header height and styling |
| UT-011 | RuleConfigurationPage > should have correct breadcrumb height and styling |
| UT-012 | RuleConfigurationPage > should have correct main content layout |
| UT-013 | RuleConfigurationPage > should have min-h-screen on root container |

## app/__tests__/page.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-014 | Homepage > renders NavigationHeader |
| UT-015 | Homepage > renders TitleSection with main title |
| UT-016 | Homepage > renders FlowHighlights section |
| UT-017 | Homepage > renders SystemCards section |

## components/homepage/__tests__/flow-card.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-018 | FlowCard > renders step name |
| UT-019 | FlowCard > renders highlight text |
| UT-020 | FlowCard > renders value text |
| UT-021 | FlowCard > applies correct background and border styles |
| UT-022 | FlowCard > applies correct size constraints |
| UT-023 | FlowCard > has hover effect class |

## components/homepage/__tests__/flow-highlights.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-024 | FlowHighlights > 应该渲染四个能力卡片 |
| UT-025 | FlowHighlights > AI辅助录入卡片 > 应该显示正确的内容 |
| UT-026 | FlowHighlights > AI预审卡片 > 应该显示正确的内容 |
| UT-027 | FlowHighlights > AI辅助审核卡片 > 应该显示正确的内容 |
| UT-028 | FlowHighlights > AI规则生成卡片 > 应该显示正确的内容 |
| UT-029 | FlowHighlights > AI规则生成卡片 > 应该使用渐变背景卡片容器 |
| UT-030 | FlowHighlights > AI规则生成卡片 > section 应有 py-6 内边距和 bg-background 背景 |
| UT-031 | FlowHighlights > AI规则生成卡片 > 非末位卡片之间应有分隔线 |

## components/homepage/__tests__/highlight-card.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-032 | HighlightCard > Content Rendering > 应该渲染卡片标题 |
| UT-033 | HighlightCard > Content Rendering > 应该渲染核心数据（32px primary） |
| UT-034 | HighlightCard > Content Rendering > 应该渲染数据标签（如果存在） |
| UT-035 | HighlightCard > Content Rendering > 应该渲染所有场景描述 |
| UT-036 | HighlightCard > Content Rendering > 场景描述应该使用 14px 字号 |
| UT-037 | HighlightCard > Content Rendering > 应该渲染技术标签 |
| UT-038 | HighlightCard > Content Rendering > 技术标签应该使用正确的样式（primary/5 背景） |
| UT-039 | HighlightCard > Card Dimensions - 关键设计规范 > 卡片应该使用正确的宽度（flex-1 min-w-[200px] max-w-[280px]） |
| UT-040 | HighlightCard > Card Dimensions - 关键设计规范 > 卡片应该使用 rounded-2xl 和 p-6 |
| UT-041 | HighlightCard > Hover Effects - 交互设计规范 > 卡片应该有悬停效果类 |
| UT-042 | HighlightCard > Hover Effects - 交互设计规范 > 卡片应该有过渡动画 |
| UT-043 | HighlightCard > Icon Container - 图标样式规范 > 图标容器应该使用 primary/10 背景 |
| UT-044 | HighlightCard > Icon Container - 图标样式规范 > 图标容器应该是圆角正方形（h-10 w-10 rounded-lg） |
| UT-045 | HighlightCard > Icon Container - 图标样式规范 > 图标应该居中显示 |
| UT-046 | HighlightCard > Typography Hierarchy - 字体层级规范 > 标题应该使用 2xl 字号和 bold 字重 |
| UT-047 | HighlightCard > Typography Hierarchy - 字体层级规范 > 核心数据应该是视觉焦点（32px primary） |
| UT-048 | HighlightCard > Typography Hierarchy - 字体层级规范 > 数据标签应该是最小字号（xs） |
| UT-049 | HighlightCard > Typography Hierarchy - 字体层级规范 > 场景描述应该使用 sm 字号和 relaxed 行高 |
| UT-050 | HighlightCard > Layout and Spacing - 间距规范 > 顶部标题区应该有 mb-6 下边距 |
| UT-051 | HighlightCard > Layout and Spacing - 间距规范 > 核心数据区应该居中并有 mb-6 下边距 |
| UT-052 | HighlightCard > Layout and Spacing - 间距规范 > 场景描述应该有垂直间距 |
| UT-053 | HighlightCard > Layout and Spacing - 间距规范 > 技术标签应该水平居中 |
| UT-054 | HighlightCard > Border and Shadow - 边框阴影规范 > 卡片应该有基础边框 |
| UT-055 | HighlightCard > Border and Shadow - 边框阴影规范 > 卡片应该有基础阴影 |
| UT-056 | HighlightCard > Border and Shadow - 边框阴影规范 > 悬停时应该有更强的阴影 |
| UT-057 | HighlightCard > Accessibility - 可访问性 > 应该使用语义化的标题标签 |
| UT-058 | HighlightCard > Accessibility - 可访问性 > 应该渲染图标（对屏幕阅读器友好） |
| UT-059 | HighlightCard > Edge Cases - 边界情况 > 应该处理空数据标签（不渲染空字符串） |
| UT-060 | HighlightCard > Edge Cases - 边界情况 > 应该处理单个场景描述 |
| UT-061 | HighlightCard > Edge Cases - 边界情况 > 应该处理多个场景描述（>2） |
| UT-062 | HighlightCard > Edge Cases - 边界情况 > 应该处理长文本数据值 |
| UT-063 | HighlightCard > Edge Cases - 边界情况 > 应该处理长文本标题 |
| UT-064 | HighlightCard > Color System - 颜色系统规范 > 应该使用正确的背景色 |
| UT-065 | HighlightCard > Color System - 颜色系统规范 > 标题应该使用渐变文字效果 |
| UT-066 | HighlightCard > Color System - 颜色系统规范 > 核心数据应该使用 primary 颜色（强调） |
| UT-067 | HighlightCard > Color System - 颜色系统规范 > 数据标签应该使用 muted-foreground 颜色 |
| UT-068 | HighlightCard > Color System - 颜色系统规范 > 图标应该使用 primary 颜色 |
| UT-069 | HighlightCard > Component Integration - 组件集成 > 应该正确集成 Badge 组件 |
| UT-070 | HighlightCard > Component Integration - 组件集成 > 应该正确集成 Lucide 图标 |

## components/homepage/__tests__/navigation-header.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-071 | NavigationHeader > renders the current role badge text |
| UT-072 | NavigationHeader > renders a badge element |
| UT-073 | NavigationHeader > is fixed-positioned in the top-right corner |
| UT-074 | NavigationHeader > uses outline badge variant with background |

## components/homepage/__tests__/system-card.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-075 | SystemCard > renders card title |
| UT-076 | SystemCard > renders system type badge |
| UT-077 | SystemCard > renders description |
| UT-078 | SystemCard > renders enabled button with  |
| UT-079 | SystemCard > renders disabled button with  |
| UT-080 | SystemCard > calls router.push and setCurrentUser on button click |
| UT-081 | SystemCard > opens external URL in new window |
| UT-082 | SystemCard > does not trigger actions when disabled |
| UT-083 | SystemCard > Design Specification Validation > should use rounded-xl border radius |
| UT-084 | SystemCard > Design Specification Validation > should have hover effects |
| UT-085 | SystemCard > Design Specification Validation > should not have hover effects when disabled |
| UT-086 | SystemCard > Design Specification Validation > should have transition animation |

## components/homepage/__tests__/system-cards.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-087 | SystemCards > renders all 5 cards when activeTab is  |
| UT-088 | SystemCards > renders only frontend cards when activeTab is  |
| UT-089 | SystemCards > renders only midend card when activeTab is  |
| UT-090 | SystemCards > renders only backend card when activeTab is  |
| UT-091 | SystemCards > applies responsive grid classes |
| UT-092 | SystemCards > applies correct gap spacing |
| UT-093 | SystemCards > Content Validation > should render section title |
| UT-094 | SystemCards > Content Validation > should render all workbench names |
| UT-095 | SystemCards > Content Validation > should render external platforms |
| UT-096 | SystemCards > Design Specification > should use correct section padding |
| UT-097 | SystemCards > Design Specification > should use correct title styling |
| UT-098 | SystemCards > Design Specification > should have max-width container |

## components/homepage/__tests__/title-section.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-099 | TitleSection > 应该渲染主标题文本 |
| UT-100 | TitleSection > 应该渲染副标题文本 |
| UT-101 | TitleSection > 主标题应该使用 36px 字号和 bold 字重 |
| UT-102 | TitleSection > 副标题应该使用 16px 字号和 muted-foreground 颜色 |
| UT-103 | TitleSection > 应该使用正确的间距（pt-6 pb-8） |
| UT-104 | TitleSection > 标题和副标题之间应该有 mb-2 间距 |

## components/layout/__tests__/role-switcher.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-105 | RoleSwitcher Component > should render current user name |
| UT-106 | RoleSwitcher Component > should render current user role |

## components/material-review/__tests__/application-header.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-107 | ApplicationHeader > should display application number |
| UT-108 | ApplicationHeader > should display applicant name |
| UT-109 | ApplicationHeader > should display loan type |
| UT-110 | ApplicationHeader > should display loan amount formatted with currency symbol |
| UT-111 | ApplicationHeader > should display loan purpose |
| UT-112 | ApplicationHeader > should have back button with return text |
| UT-113 | ApplicationHeader > should display  |
| UT-114 | ApplicationHeader > should display  |
| UT-115 | ApplicationHeader > should have approve/submit action button |
| UT-116 | ApplicationHeader > with default values > should display default loan purpose when not provided |
| UT-117 | ApplicationHeader > with default values > should format smaller amounts correctly |

## components/material-review/__tests__/document-preview-highlight.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-118 | DocumentPreview - Highlight Feature > should not show highlight when no active field |
| UT-119 | DocumentPreview - Highlight Feature > should show highlight rect when field is active |
| UT-120 | DocumentPreview - Highlight Feature > should position highlight rect based on bbox coordinates |
| UT-121 | DocumentPreview - Highlight Feature > should only show highlight on matching page |
| UT-122 | DocumentPreview - Highlight Feature > should clear highlight when clearHighlight is called |
| UT-123 | DocumentPreview - Highlight Feature > should handle multiple fields on same page |

## components/material-review/__tests__/document-preview.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-124 | DocumentPreview > Image Display > should display document image |
| UT-125 | DocumentPreview > Image Display > should show all pages in scroll view |
| UT-126 | DocumentPreview > Image Display > should display alt text for images |
| UT-127 | DocumentPreview > Zoom Controls > should show zoom controls |
| UT-128 | DocumentPreview > Zoom Controls > should zoom in when clicking zoom in button |
| UT-129 | DocumentPreview > Zoom Controls > should zoom out when clicking zoom out button |
| UT-130 | DocumentPreview > Zoom Controls > should display current zoom level |
| UT-131 | DocumentPreview > Zoom Controls > should not zoom below minimum (50%) |
| UT-132 | DocumentPreview > Zoom Controls > should not zoom above maximum (200%) |
| UT-133 | DocumentPreview > Zoom Controls > should fit to window when clicking fit button |
| UT-134 | DocumentPreview > Page Navigation > should show page indicator |
| UT-135 | DocumentPreview > Page Navigation > should show next/previous buttons |
| UT-136 | DocumentPreview > Page Navigation > should disable previous button on first page |
| UT-137 | DocumentPreview > Page Navigation > should disable next button on last page |
| UT-138 | DocumentPreview > Page Navigation > should call onPageChange when clicking next button |
| UT-139 | DocumentPreview > Page Navigation > should call onPageChange when clicking previous button |
| UT-140 | DocumentPreview > Page Navigation > should scroll current page into view when page changes |
| UT-141 | DocumentPreview > Rotate Controls > should show rotate button |
| UT-142 | DocumentPreview > Rotate Controls > should rotate image when clicking rotate button |
| UT-143 | DocumentPreview > Rotate Controls > should cycle through rotation angles (0, 90, 180, 270) |
| UT-144 | DocumentPreview > Loading States > should show loading skeleton when images are loading |
| UT-145 | DocumentPreview > Loading States > should hide loading skeleton when images are loaded |
| UT-146 | DocumentPreview > Error Handling > should show error message when no files are provided |
| UT-147 | DocumentPreview > Error Handling > should handle image load errors gracefully |
| UT-148 | DocumentPreview > Accessibility > should have proper ARIA labels |
| UT-149 | DocumentPreview > Accessibility > should have keyboard navigation support |
| UT-150 | DocumentPreview > Accessibility > should support + and - keys for zoom |
| UT-151 | DocumentPreview > Coordinate Highlighting > should show highlight overlay when coordinates are provided |
| UT-152 | DocumentPreview > Coordinate Highlighting > should not show highlight overlay when no coordinates are provided |
| UT-153 | DocumentPreview > Coordinate Highlighting > should position highlight overlay correctly |
| UT-154 | DocumentPreview > Coordinate Highlighting > should clear highlight when clicking outside |

## components/material-review/__tests__/ocr-results-panel-case-switch.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-155 | OcrResultsPanel - Case Switch > should display bad case data by default |
| UT-156 | OcrResultsPanel - Case Switch > should display good case data when caseType is switched to good (TODO: fix good case data structure) |
| UT-157 | OcrResultsPanel - Case Switch > should switch back to bad case data when caseType is changed back |
| UT-158 | OcrResultsPanel - Case Switch > should render multiple pages from JSON data |
| UT-159 | OcrResultsPanel - Case Switch > should render transaction data for each page |
| UT-160 | OcrResultsPanel - Case Switch > should display account basic information section |

## components/material-review/__tests__/ocr-results-panel-click.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-161 | OcrResultsPanel - Click Events > should trigger setActiveField when clicking bank name field |
| UT-162 | OcrResultsPanel - Click Events > should trigger setActiveField when clicking account holder field |
| UT-163 | OcrResultsPanel - Click Events > should switch active field when clicking different fields |
| UT-164 | OcrResultsPanel - Click Events > should have cursor-pointer class for clickable fields |
| UT-165 | OcrResultsPanel - Click Events > should have hover effect class for visual feedback |
| UT-166 | OcrResultsPanel - Click Events > should trigger setActiveField when clicking account number field |
| UT-167 | OcrResultsPanel - Click Events > should trigger setActiveField when clicking period field |
| UT-168 | OcrResultsPanel - Click Events > should trigger setActiveField when clicking transaction fields |

## components/material-review/__tests__/ocr-results-tab.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-169 | OcrResultsTab > Account Information Display > should display account number |
| UT-170 | OcrResultsTab > Account Information Display > should display bank name |
| UT-171 | OcrResultsTab > Account Information Display > should display account holder name |
| UT-172 | OcrResultsTab > Account Information Display > should display period information |
| UT-173 | OcrResultsTab > Account Information Display > should display field labels |
| UT-174 | OcrResultsTab > Transaction Table Display > should display transaction table |
| UT-175 | OcrResultsTab > Transaction Table Display > should display transaction table headers |
| UT-176 | OcrResultsTab > Transaction Table Display > should display transaction data for current page |
| UT-177 | OcrResultsTab > Transaction Table Display > should display all transactions for the current page |
| UT-178 | OcrResultsTab > Multi-Page Support > should display page selector |
| UT-179 | OcrResultsTab > Multi-Page Support > should show all page buttons |
| UT-180 | OcrResultsTab > Multi-Page Support > should highlight current page button |
| UT-181 | OcrResultsTab > Multi-Page Support > should update displayed data when page changes |
| UT-182 | OcrResultsTab > Multi-Page Support > should display correct transaction count for each page |
| UT-183 | OcrResultsTab > Multi-Page Support > should display page section headers |
| UT-184 | OcrResultsTab > Field Click Highlighting > should call onFieldClick when account number is clicked |
| UT-185 | OcrResultsTab > Field Click Highlighting > should pass field coordinates when field is clicked |
| UT-186 | OcrResultsTab > Field Click Highlighting > should show visual feedback on field hover |
| UT-187 | OcrResultsTab > Confirm Button > should display confirm button |
| UT-188 | OcrResultsTab > Confirm Button > should call onConfirm when confirm button is clicked |
| UT-189 | OcrResultsTab > Confirm Button > should show check icon on confirm button |
| UT-190 | OcrResultsTab > Loading States > should show loading skeleton when data is loading |
| UT-191 | OcrResultsTab > Loading States > should hide loading skeleton when data is loaded |
| UT-192 | OcrResultsTab > Error Handling > should show error message when no data is provided |
| UT-193 | OcrResultsTab > Error Handling > should show error message for invalid page number |
| UT-194 | OcrResultsTab > Accessibility > should have proper ARIA labels |
| UT-195 | OcrResultsTab > Accessibility > should have accessible table headers |
| UT-196 | OcrResultsTab > Accessibility > should support keyboard navigation for page selector |
| UT-197 | OcrResultsTab > Data Formatting > should format currency amounts correctly |
| UT-198 | OcrResultsTab > Data Formatting > should format dates correctly |
| UT-199 | OcrResultsTab > Data Formatting > should distinguish between income and expense |

## components/material-review/__tests__/validation-conclusion-tab.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-200 | ValidationConclusionTab > 应该显示校验摘要（材料名 + 整体状态） |
| UT-201 | ValidationConclusionTab > 应该显示失败项的详细信息 |
| UT-202 | ValidationConclusionTab > 应该显示通过项的成功状态 |
| UT-203 | ValidationConclusionTab > 失败项应排在通过项前面 |
| UT-204 | ValidationConclusionTab > 失败项有回调时应显示“更新材料”按钮并触发 |
| UT-205 | ValidationConclusionTab > 无失败项时整体状态应为“全部通过” |
| UT-206 | ValidationConclusionTab > 通过项应显示默认校验结果文案 |

## components/material-review/__tests__/validation-item.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-207 | ValidationItem > should show update button for failed items |
| UT-208 | ValidationItem > should not show update button for passed items |
| UT-209 | ValidationItem > should call onUpdateMaterial when button clicked |
| UT-210 | ValidationItem > should not show update button when onUpdateMaterial is not provided |
| UT-211 | ValidationItem > should display rule name |
| UT-212 | ValidationItem > should display failure reason for failed items |
| UT-213 | ValidationItem > should display affected pages for failed items |
| UT-214 | ValidationItem > should display passed status message for passed items |

## components/material-review/__tests__/validation-panel-hook-integration.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-215 | ValidationPanel Hook Integration > should use useBankFlowData Hook to get validation data |
| UT-216 | ValidationPanel Hook Integration > should respond to validation data changes from Hook |
| UT-217 | ValidationPanel Hook Integration > should not use hardcoded MOCK_VALIDATION_DATA anymore |

## components/material-review/__tests__/validation-summary.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-218 | ValidationSummary > should show warning status when has failures |
| UT-219 | ValidationSummary > should show success status when all passed |
| UT-220 | ValidationSummary > should display material name in the title |
| UT-221 | ValidationSummary > should display default material name when not provided |

## components/operation-log/__tests__/operation-log-sidebar.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-222 | OperationLogSidebar > should render operation logs when open |
| UT-223 | OperationLogSidebar > should not render when closed |
| UT-224 | OperationLogSidebar > should display time information |
| UT-225 | OperationLogSidebar > should display operator roles |
| UT-226 | OperationLogSidebar > should call onClose when close button clicked |
| UT-227 | OperationLogSidebar > should display empty state when no logs |
| UT-228 | OperationLogSidebar > should display logs in chronological order (newest first) |

## components/rule-configuration/audit-points-list.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-229 | AuditPointsList Component > should render audit points and rules |
| UT-230 | AuditPointsList Component > should show rule count in button |
| UT-231 | AuditPointsList Component > should toggle audit point and all its rules |
| UT-232 | AuditPointsList Component > should toggle individual rule |
| UT-233 | AuditPointsList Component > should auto-check audit point when all rules are checked |
| UT-234 | AuditPointsList Component > should expand/collapse audit point |
| UT-235 | AuditPointsList Component > should call onEnable when button clicked |
| UT-236 | AuditPointsList Component > should disable button when no rules are enabled |

## components/rule-configuration/policy-file-selector-dialog.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-237 | PolicyFileSelectorDialog Component > should not render when closed |
| UT-238 | PolicyFileSelectorDialog Component > should render dialog when open |
| UT-239 | PolicyFileSelectorDialog Component > should display policy files with categories |
| UT-240 | PolicyFileSelectorDialog Component > should have default selection |
| UT-241 | PolicyFileSelectorDialog Component > should change selection when clicking on file |
| UT-242 | PolicyFileSelectorDialog Component > should call onSelect with policy ID and file when confirmed |
| UT-243 | PolicyFileSelectorDialog Component > should call onClose when cancel button clicked |
| UT-244 | PolicyFileSelectorDialog Component > should show hint message |

## components/rule-configuration/policy-file-upload.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-245 | PolicyFileUpload Component > should render idle state with upload prompt |
| UT-246 | PolicyFileUpload Component > should open file selection dialog when clicked |
| UT-247 | PolicyFileUpload Component > should display parsing steps when file is selected |
| UT-248 | PolicyFileUpload Component > should show completion state after parsing |
| UT-249 | PolicyFileUpload Component > should allow reupload after completion |

## components/rule-configuration/success-dialog.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-250 | SuccessDialog Component > should not render when closed |
| UT-251 | SuccessDialog Component > should render success information when open |
| UT-252 | SuccessDialog Component > should display formatted date time |
| UT-253 | SuccessDialog Component > should display rule summary |
| UT-254 | SuccessDialog Component > should display applicable scope |
| UT-255 | SuccessDialog Component > should call onClose when button clicked |
| UT-256 | SuccessDialog Component > should return null when result is null |
| UT-257 | SuccessDialog Component > should display summary card with border |

## components/shared/StatusBadge.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-258 | StatusBadge Component > Rendering > renders badge with text content |
| UT-259 | StatusBadge Component > Rendering > renders with default pending status |
| UT-260 | StatusBadge Component > Rendering > applies custom className |
| UT-261 | StatusBadge Component > Rendering > forwards HTML attributes |
| UT-262 | StatusBadge Component > Status Styles > applies correct styles for ${status} status |
| UT-263 | StatusBadge Component > Status Styles > applies border classes |
| UT-264 | StatusBadge Component > Status Styles > applies text color classes |
| UT-265 | StatusBadge Component > Status Styles > applies dark mode classes |
| UT-266 | StatusBadge Component > Size Variants > renders small size correctly |
| UT-267 | StatusBadge Component > Size Variants > renders medium size correctly (default) |
| UT-268 | StatusBadge Component > Size Variants > renders large size correctly |
| UT-269 | StatusBadge Component > Icons > does not show icon when showIcon is false (default) |
| UT-270 | StatusBadge Component > Icons > shows default icon when showIcon is true |
| UT-271 | StatusBadge Component > Icons > shows custom icon when provided |
| UT-272 | StatusBadge Component > Icons > custom icon takes precedence over showIcon |
| UT-273 | StatusBadge Component > Icons > displays different icons for different statuses |
| UT-274 | StatusBadge Component > Accessibility > has focus ring styles |
| UT-275 | StatusBadge Component > Accessibility > has transition classes |
| UT-276 | StatusBadge Utils > mapApplicationStatusToBadge > maps submitted statuses correctly |
| UT-277 | StatusBadge Utils > mapApplicationStatusToBadge > maps pending statuses correctly |
| UT-278 | StatusBadge Utils > mapApplicationStatusToBadge > maps processing statuses correctly |
| UT-279 | StatusBadge Utils > mapApplicationStatusToBadge > maps success statuses correctly |
| UT-280 | StatusBadge Utils > mapApplicationStatusToBadge > maps rejected statuses correctly |
| UT-281 | StatusBadge Utils > mapApplicationStatusToBadge > maps completed status correctly |
| UT-282 | StatusBadge Utils > mapApplicationStatusToBadge > maps supplement status correctly |
| UT-283 | StatusBadge Utils > mapApplicationStatusToBadge > returns pending for unknown status |
| UT-284 | StatusBadge Utils > mapMaterialStatusToBadge > maps material statuses correctly |
| UT-285 | StatusBadge Utils > mapMaterialStatusToBadge > returns pending for unknown material status |
| UT-286 | StatusBadge Utils > getStatusText > returns correct text for application statuses |
| UT-287 | StatusBadge Utils > getStatusText > returns correct text for material statuses |
| UT-288 | StatusBadge Utils > getStatusText > returns status string for unknown status |
| UT-289 | StatusBadge Utils > Status Enums > ApplicationStatus has all required values |
| UT-290 | StatusBadge Utils > Status Enums > MaterialReviewStatus has all required values |
| UT-291 | StatusBadge Integration > works in a table cell |
| UT-292 | StatusBadge Integration > works with status mapping utilities |
| UT-293 | StatusBadge Integration > handles status changes |

## hooks/__tests__/use-bank-flow-data.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-294 | useBankFlowData > should return bad case data by default |
| UT-295 | useBankFlowData > should return good case data when caseType is  |
| UT-296 | useBankFlowData > should return validation data structure |
| UT-297 | useBankFlowData > should return OCR results data structure |
| UT-298 | useBankFlowData > should have correct validation summary for bad case |
| UT-299 | useBankFlowData > should have correct validation summary for good case |
| UT-300 | useBankFlowData > should include quality issues for bad case |
| UT-301 | useBankFlowData > should not include quality issues for good case |
| UT-302 | useBankFlowData > should update data when caseType changes |
| UT-303 | useBankFlowData > should satisfy BankFlowData type contract |

## hooks/__tests__/use-material-files.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-304 | useMaterialFiles with case switching > should return bad case files initially (default caseType is bad) |
| UT-305 | useMaterialFiles with case switching > should return good case files after switching to good case |
| UT-306 | useMaterialFiles with case switching > should switch back to bad case after reset |
| UT-307 | useMaterialFiles with case switching > should have unique file IDs that include caseType |
| UT-308 | useMaterialFiles with case switching > should maintain correct page numbers across case switches |

## hooks/__tests__/use-operation-logs.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-309 | useOperationLogs > should fetch logs when enabled |
| UT-310 | useOperationLogs > should not fetch logs when disabled |
| UT-311 | useOperationLogs > should handle errors gracefully |

## hooks/__tests__/use-validation-results.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-312 | useValidationResults with case switching > should return failed validation for bad case |
| UT-313 | useValidationResults with case switching > should return all passed validation for good case |
| UT-314 | useValidationResults with case switching > should update validation when case type changes |
| UT-315 | useValidationResults with case switching > should have correct validation items structure for bad case |
| UT-316 | useValidationResults with case switching > should have correct validation items structure for good case |

## lib/api/rule-configuration.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-317 | RuleConfiguration API > should return list of policy files |
| UT-318 | RuleConfiguration API > should parse policy file and return audit points |
| UT-319 | RuleConfiguration API > should throw error for non-existent policy |
| UT-320 | RuleConfiguration API > should enable rules correctly |

## lib/api/__tests__/applications.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-321 | applications API > getApplicationList > should return 10 application records |
| UT-322 | applications API > getApplicationList > should return applications sorted by submit time (newest first) |
| UT-323 | applications API > getApplicationList > should include sample record with correct data |
| UT-324 | applications API > getApplicationList > should filter by status |
| UT-325 | applications API > getApplicationList > should search by applicant name |
| UT-326 | applications API > getApplicationList > should search by application number |
| UT-327 | applications API > getApplicationList > should search case-insensitively |
| UT-328 | applications API > getApplicationList > should return empty array when no matches found |
| UT-329 | applications API > getApplicationList > should combine status filter and search |
| UT-330 | applications API > getApplicationList > should support pagination |
| UT-331 | applications API > getApplicationList > should return correct pagination metadata |
| UT-332 | applications API > getApplicationList > should return all records when pageSize is larger than total |
| UT-333 | applications API > getApplicationList > should return application with all required fields |
| UT-334 | applications API > getApplicationList > should include different statuses in demo data |
| UT-335 | applications API > getApplicationList > should include both individual and enterprise loan types |
| UT-336 | applications API > getApplicationList > should format amounts as numbers not strings |
| UT-337 | applications API > getApplicationList > should have valid submit time format |

## lib/api/__tests__/credit-approval.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-338 | Credit Approval API (Data API Tests) > getCreditApprovalData > should fetch complete credit approval data for CR2601280001 |
| UT-339 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have correct application info for ABC |
| UT-340 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have exactly 9 rules with correct counts (7 passed, 2 exceptions) |
| UT-341 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have 2 exception rules from income verification (收入水平交叉验证) |
| UT-342 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have data comparison in exception rules |
| UT-343 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have 3 passed audit point groups |
| UT-344 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have 2 passed rules in 借款人主体资格核实 group |
| UT-345 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have 3 passed rules in 个人偿债能力计算 group |
| UT-346 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have material review with 8 passed materials |
| UT-347 | Credit Approval API (Data API Tests) > getCreditApprovalData > should have materials reviewed by RFV |
| UT-348 | Credit Approval API (Data API Tests) > getCreditApprovalData > should throw error for non-existent application |
| UT-349 | Credit Approval API (Data API Tests) > submitApprovalDecision > should submit reject decision successfully |
| UT-350 | Credit Approval API (Data API Tests) > submitApprovalDecision > should submit approve decision successfully |
| UT-351 | Credit Approval API (Data API Tests) > submitApprovalDecision > should submit adjust decision successfully |
| UT-352 | Credit Approval API (Data API Tests) > generateRejectionReason > should generate rejection reason from exception rules |
| UT-353 | Credit Approval API (Data API Tests) > generateRejectionReason > should include legal basis in conclusion |

## lib/api/__tests__/dashboard.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-354 | Dashboard API > getStatistics > 应该返回正确的统计数据 |
| UT-355 | Dashboard API > getStatistics > 应该处理数据库错误 |
| UT-356 | Dashboard API > getStatistics > 应该处理空数据情况 |

## lib/api/__tests__/operation-logs.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-357 | Operation Logs API > getOperationLogs > should fetch operation logs for an application |
| UT-358 | Operation Logs API > getOperationLogs > should transform database response to OperationLog type |
| UT-359 | Operation Logs API > createOperationLog > should create a new operation log |

## lib/stores/__tests__/auth-store.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-360 | AuthStore > Initial State > should have default user as RFV (reviewer) |
| UT-361 | AuthStore > Initial State > should not be authenticated initially |
| UT-362 | AuthStore > Role Switching > should switch to account manager (客户经理) |
| UT-363 | AuthStore > Role Switching > should switch to approver (审批人) |
| UT-364 | AuthStore > Role Switching > should switch to rule_manager (规则管理员) |
| UT-365 | AuthStore > Role Permissions > should allow account manager to upload documents |
| UT-366 | AuthStore > Role Permissions > should allow reviewer to review documents |
| UT-367 | AuthStore > Role Permissions > should allow approver to approve applications |
| UT-368 | AuthStore > Role Permissions > should allow rule manager to configure rules |
| UT-369 | AuthStore > Role Permissions > should deny permissions not granted to role |
| UT-370 | AuthStore > Logout > should clear current user on logout |

## lib/stores/__tests__/notification-store.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-371 | NotificationStore > should initialize with empty notifications |
| UT-372 | NotificationStore > should add notification |
| UT-373 | NotificationStore > should mark notification as read |
| UT-374 | NotificationStore > should mark all notifications as read |
| UT-375 | NotificationStore > should filter notifications by role |
| UT-376 | NotificationStore > should count unread notifications by role |
| UT-377 | NotificationStore > should remove notification |
| UT-378 | NotificationStore > should clear all notifications |
| UT-379 | NotificationStore > should handle notification with link |
| UT-380 | NotificationStore > should sort notifications by createdAt descending |

## lib/types/rule-configuration.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-381 | RuleConfiguration Types > PolicyFile > should define PolicyFile type correctly |
| UT-382 | RuleConfiguration Types > PolicyFile > should accept 个人贷款 category |
| UT-383 | RuleConfiguration Types > PolicyFile > should accept 企业贷款 category |
| UT-384 | RuleConfiguration Types > AuditRule > should define AuditRule type correctly |
| UT-385 | RuleConfiguration Types > AuditRule > should support disabled rules |
| UT-386 | RuleConfiguration Types > AuditPoint > should define AuditPoint with nested rules |
| UT-387 | RuleConfiguration Types > AuditPoint > should support empty rules array |
| UT-388 | RuleConfiguration Types > AuditPoint > should support disabled audit point with enabled rules |
| UT-389 | RuleConfiguration Types > ParseResult > should define ParseResult type correctly |
| UT-390 | RuleConfiguration Types > ParseResult > should calculate totalRulesCount correctly |
| UT-391 | RuleConfiguration Types > UploadStatus > should support all upload status values |
| UT-392 | RuleConfiguration Types > UploadStatus > should assign idle status |
| UT-393 | RuleConfiguration Types > UploadStatus > should assign selecting status |
| UT-394 | RuleConfiguration Types > UploadStatus > should assign parsing status |
| UT-395 | RuleConfiguration Types > UploadStatus > should assign completed status |
| UT-396 | RuleConfiguration Types > ParseStep > should define ParseStep type correctly |
| UT-397 | RuleConfiguration Types > ParseStep > should support all step statuses |
| UT-398 | RuleConfiguration Types > ParseStep > should support multiple steps in sequence |
| UT-399 | RuleConfiguration Types > EnableResult > should define EnableResult type correctly |
| UT-400 | RuleConfiguration Types > EnableResult > should support individual loan scope |
| UT-401 | RuleConfiguration Types > Type Integration > should work together in a complete workflow |

## stores/__tests__/use-highlight-store.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-402 | useHighlightStore > should have initial state with no active field |
| UT-403 | useHighlightStore > should set active field |
| UT-404 | useHighlightStore > should clear highlight |
| UT-405 | useHighlightStore > should switch between fields |

## stores/__tests__/use-material-case-store.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-406 | useMaterialCaseStore > should initialize with bad case state |
| UT-407 | useMaterialCaseStore > should switch to good case |
| UT-408 | useMaterialCaseStore > should reset to bad case |

## tests/components/credit-approval/__tests__/action-bar.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-409 | ActionBar > AI建议文字显示 > should display reject recommendation when there are exceptions |
| UT-410 | ActionBar > AI建议文字显示 > should display approve recommendation when there are no exceptions |
| UT-411 | ActionBar > AI建议文字显示 > should handle different exception counts correctly |
| UT-412 | ActionBar > 按钮状态逻辑 > should show  |
| UT-413 | ActionBar > 按钮状态逻辑 > should NOT show  |
| UT-414 | ActionBar > 按钮状态逻辑 > should show  |
| UT-415 | ActionBar > 按钮状态逻辑 > should NOT show  |
| UT-416 | ActionBar > 按钮状态逻辑 > should apply red background to reject button when there are exceptions |
| UT-417 | ActionBar > 按钮状态逻辑 > should apply green background to approve button when there are no exceptions |
| UT-418 | ActionBar > 按钮状态逻辑 > should apply amber background to approve button when there are exceptions |
| UT-419 | ActionBar > 固定定位样式 > should have fixed positioning at bottom |
| UT-420 | ActionBar > 固定定位样式 > should have z-50 for proper layering |
| UT-421 | ActionBar > 固定定位样式 > should have height of 88px |
| UT-422 | ActionBar > 固定定位样式 > should have white background and border |
| UT-423 | ActionBar > 点击事件回调 > should call onReject when reject button is clicked |
| UT-424 | ActionBar > 点击事件回调 > should call onAdjust when adjust button is clicked |
| UT-425 | ActionBar > 点击事件回调 > should call onApprove when approve button is clicked |
| UT-426 | ActionBar > 点击事件回调 > should handle multiple clicks correctly |
| UT-427 | ActionBar > 无障碍访问 > should have proper button roles |
| UT-428 | ActionBar > 无障碍访问 > should have meaningful button text |
| UT-429 | ActionBar > 无障碍访问 > should be keyboard accessible |
| UT-430 | ActionBar > 边界情况 > should handle 0 exceptions correctly |
| UT-431 | ActionBar > 边界情况 > should handle large exception count |
| UT-432 | ActionBar > 边界情况 > should not crash with undefined callbacks |

## tests/components/credit-approval/__tests__/application-summary.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-433 | ApplicationSummary > should render the application info card with title |
| UT-434 | ApplicationSummary > should display applicant name and ID number |
| UT-435 | ApplicationSummary > should display formatted application amount with thousand separators |
| UT-436 | ApplicationSummary > should display loan term in months |
| UT-437 | ApplicationSummary > should apply correct styling to the amount field |
| UT-438 | ApplicationSummary > should display loan purpose and application date |
| UT-439 | ApplicationSummary > should display all field labels |
| UT-440 | ApplicationSummary > should render with white card background |
| UT-441 | ApplicationSummary > should use responsive grid layout as per design spec |

## tests/components/credit-approval/__tests__/exception-rule-card.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-442 | ExceptionRuleCard > Visual Design - Red Highlight > should have red border and red background |
| UT-443 | ExceptionRuleCard > Visual Design - Red Highlight > should display severity badge with red background |
| UT-444 | ExceptionRuleCard > Visual Design - Red Highlight > should display audit point label |
| UT-445 | ExceptionRuleCard > Conclusion Highlight Box > should display conclusion in red highlight box with AI indicator |
| UT-446 | ExceptionRuleCard > Data Comparison Table > should display data comparison table when data_comparison exists |
| UT-447 | ExceptionRuleCard > Data Comparison Table > should not display data comparison table when data_comparison is undefined |
| UT-448 | ExceptionRuleCard > Collapsible Sections > should toggle reference section visibility |
| UT-449 | ExceptionRuleCard > Collapsible Sections > should toggle legal basis section visibility |
| UT-450 | ExceptionRuleCard > Content Display > should display rule description |
| UT-451 | ExceptionRuleCard > Content Display > should display judgment reason |
| UT-452 | ExceptionRuleCard > Content Display > should handle reference as array |
| UT-453 | ExceptionRuleCard > Content Display > should handle reference as string |

## tests/components/credit-approval/__tests__/material-category-card.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-454 | MaterialCategoryCard > should display category name and passed count |
| UT-455 | MaterialCategoryCard > should display reviewer name |
| UT-456 | MaterialCategoryCard > should display passed icon for each material |
| UT-457 | MaterialCategoryCard > should display material name, time, and summary |
| UT-458 | MaterialCategoryCard > should have minimum width class |
| UT-459 | MaterialCategoryCard > should have correct background color |
| UT-460 | MaterialCategoryCard > should handle category with different material counts |

## tests/components/credit-approval/__tests__/material-summary.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-461 | MaterialSummary > should display title |
| UT-462 | MaterialSummary > should display reviewer name |
| UT-463 | MaterialSummary > should display review completion time |
| UT-464 | MaterialSummary > should display total passed materials count |
| UT-465 | MaterialSummary > should render all category cards |
| UT-466 | MaterialSummary > should have responsive grid layout classes |
| UT-467 | MaterialSummary > should render MaterialCategoryCard components |
| UT-468 | MaterialSummary > should display all materials from all categories |

## tests/components/credit-approval/__tests__/passed-rule-group.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-469 | PassedRuleGroup > should display group title and pass count |
| UT-470 | PassedRuleGroup > should be collapsed by default |
| UT-471 | PassedRuleGroup > should expand when title is clicked |
| UT-472 | PassedRuleGroup > should collapse when title is clicked again |
| UT-473 | PassedRuleGroup > should display all rule details when expanded |
| UT-474 | PassedRuleGroup > should display reference as array when expanded |
| UT-475 | PassedRuleGroup > should display legal basis when expanded |

## tests/integration/database-schema.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-476 | 数据库 Schema 验证 > schema.sql 文件应该存在 |
| UT-477 | 数据库 Schema 验证 > seed.sql 文件应该存在 |
| UT-478 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 roles 表 |
| UT-479 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 users 表 |
| UT-480 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 stages 表 |
| UT-481 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 statuses 表 |
| UT-482 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 applications 表 |
| UT-483 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 material_types 表 |
| UT-484 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 materials 表 |
| UT-485 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 material_files 表 |
| UT-486 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 ocr_results 表 |
| UT-487 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 validation_results 表 |
| UT-488 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 operation_logs 表 |
| UT-489 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 rejection_reasons 表 |
| UT-490 | 数据库 Schema 验证 > Schema 应该包含所有 13 张表 > 应该包含 notifications 表 |
| UT-491 | 数据库 Schema 验证 > Schema 应该定义外键关系 > users.role_id 应该引用 roles |
| UT-492 | 数据库 Schema 验证 > Schema 应该定义外键关系 > statuses.stage_id 应该引用 stages |
| UT-493 | 数据库 Schema 验证 > Schema 应该定义外键关系 > applications 应该引用 stages 和 statuses |
| UT-494 | 数据库 Schema 验证 > Schema 应该定义外键关系 > materials 应该引用 applications 和 material_types |
| UT-495 | 数据库 Schema 验证 > Schema 应该定义外键关系 > material_files 应该引用 materials |
| UT-496 | 数据库 Schema 验证 > Schema 应该定义外键关系 > ocr_results 应该引用 material_files |
| UT-497 | 数据库 Schema 验证 > Schema 应该定义外键关系 > validation_results 应该引用 materials |
| UT-498 | 数据库 Schema 验证 > Schema 应该包含索引优化 > 应该为 users 创建 role_id 索引 |
| UT-499 | 数据库 Schema 验证 > Schema 应该包含索引优化 > 应该为 applications 创建必要索引 |
| UT-500 | 数据库 Schema 验证 > Schema 应该包含索引优化 > 应该为 materials 创建必要索引 |
| UT-501 | 数据库 Schema 验证 > Schema 应该包含索引优化 > 应该为 operation_logs 创建必要索引 |
| UT-502 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入 4 个角色 |
| UT-503 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入 4 个用户 |
| UT-504 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入 3 个阶段 |
| UT-505 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入主演示数据（ABC） |
| UT-506 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入 10 条申请记录 |
| UT-507 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入ABC的 8 项材料 |
| UT-508 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入银行流水的 3 页文件 |
| UT-509 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入 OCR 解析结果 |
| UT-510 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入校验结果 |
| UT-511 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入操作日志 |
| UT-512 | 数据库 Schema 验证 > Seed 数据应该包含演示数据 > 应该插入预定义打回原因 |
| UT-513 | 数据库 Schema 验证 > TypeScript 类型定义 > 应该导出 Database 类型 |
| UT-514 | 数据库 Schema 验证 > TypeScript 类型定义 > 应该包含所有 13 张表的类型定义 |
| UT-515 | 数据库 Schema 验证 > TypeScript 类型定义 > 应该定义 Row、Insert、Update 类型 |
| UT-516 | 数据库 Schema 验证 > TypeScript 类型定义 > 应该导出便捷类型 |
| UT-517 | 数据库 Schema 验证 > TypeScript 类型定义 > 应该定义关联查询类型 |

## tests/integration/database.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-518 | 数据库 Schema 测试 > 表 1: roles - 角色表 > 应该包含 4 个角色 |
| UT-519 | 数据库 Schema 测试 > 表 1: roles - 角色表 > 应该有正确的字段结构 |
| UT-520 | 数据库 Schema 测试 > 表 2: users - 用户表 > 应该包含 4 个用户 |
| UT-521 | 数据库 Schema 测试 > 表 2: users - 用户表 > 应该正确关联角色 |
| UT-522 | 数据库 Schema 测试 > 表 3: stages - 审核阶段表 > 应该包含 3 个阶段 |
| UT-523 | 数据库 Schema 测试 > 表 3: stages - 审核阶段表 > 应该有正确的排序 |
| UT-524 | 数据库 Schema 测试 > 表 4: statuses - 状态表 > 应该包含 9 个状态 |
| UT-525 | 数据库 Schema 测试 > 表 4: statuses - 状态表 > 应该正确关联阶段 |
| UT-526 | 数据库 Schema 测试 > 表 4: statuses - 状态表 > 应该包含所有必需状态 |
| UT-527 | 数据库 Schema 测试 > 表 5: applications - 申请表 > 应该包含 10 条申请记录 |
| UT-528 | 数据库 Schema 测试 > 表 5: applications - 申请表 > 应该包含主演示数据（ABC） |
| UT-529 | 数据库 Schema 测试 > 表 5: applications - 申请表 > 应该正确关联当前状态 |
| UT-530 | 数据库 Schema 测试 > 表 6: material_types - 材料类型表 > 应该包含 8 种材料类型 |
| UT-531 | 数据库 Schema 测试 > 表 6: material_types - 材料类型表 > 应该包含所有必需材料类型 |
| UT-532 | 数据库 Schema 测试 > 表 6: material_types - 材料类型表 > 应该区分个人和企业材料 |
| UT-533 | 数据库 Schema 测试 > 表 7: materials - 材料记录表 > 应该包含ABC的 8 项材料 |
| UT-534 | 数据库 Schema 测试 > 表 7: materials - 材料记录表 > 应该有 7 项已通过材料 |
| UT-535 | 数据库 Schema 测试 > 表 7: materials - 材料记录表 > 应该有 1 项待审核银行流水 |
| UT-536 | 数据库 Schema 测试 > 表 8: material_files - 材料文件表 > 应该包含银行流水的 3 页文件 |
| UT-537 | 数据库 Schema 测试 > 表 8: material_files - 材料文件表 > 应该有正确的页码排序 |
| UT-538 | 数据库 Schema 测试 > 表 9: ocr_results - OCR 解析结果表 > 应该包含银行流水的 OCR 结果 |
| UT-539 | 数据库 Schema 测试 > 表 9: ocr_results - OCR 解析结果表 > 应该包含结构化解析数据 |
| UT-540 | 数据库 Schema 测试 > 表 10: validation_results - 校验结果表 > 应该包含银行流水的校验结果 |
| UT-541 | 数据库 Schema 测试 > 表 10: validation_results - 校验结果表 > 应该包含规则校验详情 |
| UT-542 | 数据库 Schema 测试 > 表 11: operation_logs - 操作日志表 > 应该记录操作日志 |
| UT-543 | 数据库 Schema 测试 > 表 11: operation_logs - 操作日志表 > 应该关联操作人和申请 |
| UT-544 | 数据库 Schema 测试 > 表 12: rejection_reasons - 打回原因表 > 应该定义打回原因类型 |
| UT-545 | 数据库 Schema 测试 > 表 12: rejection_reasons - 打回原因表 > 应该关联材料类型 |
| UT-546 | 数据库 Schema 测试 > 表 13: notifications - 通知表 > 应该包含通知记录 |
| UT-547 | 数据库 Schema 测试 > 表 13: notifications - 通知表 > 应该关联接收人 |

## types/__tests__/credit-approval.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-548 | Credit Approval Types (RED - Type Definition Tests) > ApprovalDecisionType > should support all decision types |
| UT-549 | Credit Approval Types (RED - Type Definition Tests) > SeverityLevel > should support all severity levels |
| UT-550 | Credit Approval Types (RED - Type Definition Tests) > AuditPoint > should include all 4 audit points |
| UT-551 | Credit Approval Types (RED - Type Definition Tests) > DataComparisonItem > should have required fields for data comparison |
| UT-552 | Credit Approval Types (RED - Type Definition Tests) > ExceptionRule > should have complete structure for exception rule |
| UT-553 | Credit Approval Types (RED - Type Definition Tests) > PassedRule > should have structure for passed rule |
| UT-554 | Credit Approval Types (RED - Type Definition Tests) > PassedRuleGroup > should group passed rules by audit point |
| UT-555 | Credit Approval Types (RED - Type Definition Tests) > RuleResult > should have correct structure with rule counts |
| UT-556 | Credit Approval Types (RED - Type Definition Tests) > RuleResult > should calculate counts correctly from actual data |
| UT-557 | Credit Approval Types (RED - Type Definition Tests) > MaterialItem > should have structure for material item |
| UT-558 | Credit Approval Types (RED - Type Definition Tests) > MaterialCategory > should group materials by category |
| UT-559 | Credit Approval Types (RED - Type Definition Tests) > MaterialSummary > should summarize all materials with 8 items |
| UT-560 | Credit Approval Types (RED - Type Definition Tests) > ApplicationSummary > should have complete application info for ABC |
| UT-561 | Credit Approval Types (RED - Type Definition Tests) > ApprovalDecision > should have structure for reject decision |
| UT-562 | Credit Approval Types (RED - Type Definition Tests) > ApprovalResult > should combine decision with application info |
| UT-563 | Credit Approval Types (RED - Type Definition Tests) > CreditApprovalData > should have complete data structure |

## types/__tests__/material-types.test.ts

| 用例 ID | 用例名称 |
|---|---|
| UT-564 | Material Types (RED - Initial Import Test) > should export MaterialCategory type |
| UT-565 | Material Types (RED - Initial Import Test) > should have exactly 11 material types with correct codes |
| UT-566 | Material Types (RED - Initial Import Test) > should have 4 categories |
| UT-567 | Material Types (RED - Initial Import Test) > should have valid status types |
| UT-568 | Material Types (RED - Initial Import Test) > PERSONAL_CREDIT_MATERIALS should contain 11 materials with proper structure |
| UT-569 | Material Types (RED - Initial Import Test) > should have correct categorization (4类11种) |
| UT-570 | Material Types (RED - Initial Import Test) > should have all required material types in PERSONAL_CREDIT_MATERIALS |

## __tests__/app/page.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-571 | HomePage Integration > 应该渲染完整的首页 |
| UT-572 | HomePage Integration > 应该渲染管理员标识 |
| UT-573 | HomePage Integration > 应该渲染工作台选择区 |
| UT-574 | HomePage Integration > 应该按正确顺序渲染页面区域 |
| UT-575 | HomePage Integration > 应该渲染所有技术标签 |
| UT-576 | HomePage Integration > 应该渲染所有场景描述 |
| UT-577 | HomePage Integration > 应该渲染数据标签 |
| UT-578 | HomePage Integration > 应该有正确的背景颜色 |

## __tests__/components/homepage/index.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-579 | Homepage Components Index > 应该导出 NavigationHeader |
| UT-580 | Homepage Components Index > 应该导出 TitleSection |
| UT-581 | Homepage Components Index > 应该导出 FlowCard |
| UT-582 | Homepage Components Index > 应该导出 FlowHighlights |
| UT-583 | Homepage Components Index > 应该导出 HighlightCard |
| UT-584 | Homepage Components Index > 应该导出 SystemCard |
| UT-585 | Homepage Components Index > 应该导出 SystemCards |
| UT-586 | Homepage Components Index > 应该导出 systemCards 数据 |

## __tests__/components/homepage/navigation-header.test.tsx

| 用例 ID | 用例名称 |
|---|---|
| UT-587 | NavigationHeader > 应该渲染系统管理员徽章 |
| UT-588 | NavigationHeader > 应该在右上角显示（固定定位） |

共 588 条用例，53 个测试文件。
