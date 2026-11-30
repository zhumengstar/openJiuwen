// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { summarizeKnowledgeFiles } from './lib/knowledgeDocument';

function dataSourceLabel(businessData) {
  if (businessData?.ready === true) { return '已就绪'; }
  if (businessData?.configured === true) { return '配置待完善'; }
  return businessData?.configured === false ? '未配置' : '待确认';
}

export default function KnowledgeOverview({ pkg, viewVersion, viewingActive,
  tree, treeLoading, treeError, onNavigate }) {
  const fileCount = treeError ? '暂时无法读取' : `${summarizeKnowledgeFiles(tree)} 个`;
  return (
    <div className="kb-overview">
      <header>
        <span className="kb-overview-label">知识包概览</span>
        <h2>{pkg.name || pkg.id}</h2>
        <p>{pkg.description || '浏览当前版本的知识文件、本体关系和数据源配置。'}</p>
      </header>
      <dl className="kb-overview-facts">
        <div><dt>当前查看版本</dt><dd>{viewVersion || '—'}{!viewingActive && '（历史只读）'}</dd></div>
        <div><dt>知识文件</dt><dd>{treeLoading ? '加载中…' : fileCount}</dd></div>
        <div><dt>业务数据源</dt><dd>{dataSourceLabel(pkg.business_data)}</dd></div>
      </dl>
      <div className="kb-overview-actions">
        <button type="button" className="btn btn-p" onClick={() => onNavigate('files')}>浏览知识文件</button>
        <button type="button" className="btn" onClick={() => onNavigate('data')}>查看数据源</button>
        <button type="button" className="btn" onClick={() => onNavigate('graph')}>查看本体图</button>
      </div>
      <p className="kb-overview-note">
        知识文件和本体图对应所选版本；业务数据源与记忆进化对应当前工作空间。模型是否可用，请在知识问答中确认。
      </p>
    </div>
  );
}
