import { createContext, useContext } from 'react';

/**
 * 正文 ↔ 溯源页签 联动上下文(框架级,WritingAgentView 提供)。
 *
 * 正文角标(CitationBadge)点击 → openTrace(citeId):框架切右栏到溯源卡片并
 * 记录 focusCiteId;溯源卡片(TracePanel)读 focusCiteId 做展开分组 + 滚动定位
 * + 高亮渐隐。无提供者时(非 writing 视图复用渲染器)openTrace 为空操作,
 * 角标仍渲染、点击无副作用。
 */
export interface TraceFocusApi {
  /** 正文角标点击:切换右栏到溯源卡片并定位该条 */
  openTrace: (citeId: string) => void;
  /** 当前定位中的溯源条(由 TracePanel 消费) */
  focusCiteId: string | null;
}

const noop = () => {};

export const TraceFocusContext = createContext<TraceFocusApi>({
  openTrace: noop,
  focusCiteId: null,
});

export function useTraceFocus(): TraceFocusApi {
  return useContext(TraceFocusContext);
}
