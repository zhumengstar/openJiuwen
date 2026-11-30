export function getFragment() { return null; }
export const getFragmentMeta = () => null;
// 供 MessageRenderer/agentUi 链打包测试用（真实注册表带 import.meta.glob + @fragments/*，esbuild 打不进）：
// null=无碎片，消费方回落 DefaultBubble / 空岗色。
export const getBubbleRenderer = () => null;
export const getAgentMeta = () => null;
