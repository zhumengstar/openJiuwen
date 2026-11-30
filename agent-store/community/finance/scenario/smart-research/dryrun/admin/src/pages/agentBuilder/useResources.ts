import { useCallback, useEffect, useState } from 'react';
import { fetchSkills, fetchKnowledgeBases, fetchMcps, fetchModels, fetchDatabaseConfig } from '../../services/resources';
import type { SkillItem, KnowledgeBase, McpService, ModelConfig, DatabaseStatus } from '../../types';
import type { WizardResources } from './types';

/**
 * 向导资源加载：挂载拉取 + refresh 静默刷新。
 * 过滤口径：技能仅 published（沿用旧向导）；MCP 排除 enabled===false；模型/知识库不过滤
 * （状态仅作展示，避免误隐藏 undefined 状态的资源）。
 * 另拉系统数据库连接状态（dbStatus，非 MCP 协议），供「MCP 数据库」渠道子菜单展示后端已连库。
 */
export function useWizardResources(): WizardResources {
  const [skills, setSkills] = useState<SkillItem[]>([]);
  const [kbs, setKbs] = useState<KnowledgeBase[]>([]);
  const [mcps, setMcps] = useState<McpService[]>([]);
  const [models, setModels] = useState<ModelConfig[]>([]);
  const [dbStatus, setDbStatus] = useState<DatabaseStatus | undefined>(undefined);
  const [loading, setLoading] = useState(true);

  const load = useCallback(async () => {
    try {
      const [sk, kb, mcp, md, db] = await Promise.all([
        fetchSkills(),
        fetchKnowledgeBases(),
        fetchMcps(),
        fetchModels(),
        fetchDatabaseConfig(),
      ]);
      setSkills((sk || []).filter((s: SkillItem) => s.status === 'published'));
      setKbs(kb || []);
      setMcps((mcp || []).filter((m: McpService) => m.enabled !== false));
      setModels(md || []);
      setDbStatus(db?.status);
    } catch {
      // getOrFallback 已兜底空数组；这里静默即可
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  return {
    skills,
    kbs,
    mcps,
    models,
    dbStatus,
    loading,
    refresh: () => {
      void load();
    },
  };
}
