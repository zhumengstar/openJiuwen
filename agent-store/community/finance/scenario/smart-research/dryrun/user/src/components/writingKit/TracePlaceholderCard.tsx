/**
 * @deprecated 已由真实现 ./TraceCard 替代(编排碎片溯源闭环:调
 * /api/citations 四源读回 + 共享 TraceCardShell 渲染)。
 * 保留导出名与文件路径,兼容服务器已生成碎片 manifest 里的
 * `import { TracePlaceholderCard } from '@/components/writingKit'`——
 * 旧生成物无需重新生成,下次前端构建即指向真实现。新代码请直接用 TraceCard。
 */
export { default } from './TraceCard';
