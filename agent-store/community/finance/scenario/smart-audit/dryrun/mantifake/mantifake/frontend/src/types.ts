export interface VerificationTask {
  id: string;
  files: File[];
  scenarioId: string;
  enableOfficialVerify: boolean;
  enableLlmJudgement: boolean;
  createdAt: number;
}

export type FileStatus = 'pending' | 'uploading' | 'analyzing' | 'completed' | 'error';

export interface FileAnalysisState {
  fileId: string;
  file: File;
  previewUrl: string;
  status: FileStatus;
  progressMsg: string;
  stepTimings: { step: string; duration: string }[];
  lastStepStartTime?: number;
  resultData?: any; // The JSON response from backend
  error?: string;
  savedFilename?: string; // 服务器上保存的文件名（上传成功后记录，用于安全重试）
  pipelineMode?: 'parallel' | 'serial';
  pipelineSteps?: PipelineStep[];
}

export interface PipelineStep {
  step_id: string;
  label: string;
  status: 'pending' | 'running' | 'done' | 'skipped';
  elapsed_ms?: number | null;
}

export interface TaskState {
  taskId: string;
  files: FileAnalysisState[];
  currentFileIndex: number;
}

export interface HistoryRecord {
  task_id?: string;
  batch_id?: string;
  id?: string;
  filename?: string;
  original_filename?: string;
  scenario: string;
  scenario_name?: string;
  scenario_id?: string;
  timestamp: string;
  elapsed_ms?: number;
  time_cost?: string;
  result: any;
  judgement_mode?: 'parallel' | 'serial' | string;
  final_business_verdict?: any;
  // Extra fields that could be added in backend or computed here
  image_urls?: string[]; // For rendering the overlay
  image_url?: string; // Legacy single image url
}

export interface RoutingScenario {
  id: string;
  name: string;
  description: string;
}

export interface DetectorInfo {
  name: string;
  ready: boolean;
  paper: string;
}

export interface AppSettings {
  llm_provider: string;
  llm_base_url: string;
  llm_api_key: string;
  llm_model: string;
  llm_temperature?: number;
  llm_timeout?: number;
  llm_max_retries?: number;
  llm_prompt?: string;
  enabled_detectors?: string[];
  // 判定阈值
  ai_high_threshold?: number;
  ai_medium_threshold?: number;
  tamper_strong_threshold?: number;
  tamper_medium_threshold?: number;
  tamper_fake_threshold?: number;
  tamper_strong_evidence_threshold?: number;
  mvss_max_tampered_ratio?: number;
  // 判定策略：strict(从严) | lenient(从宽) | llm_based(以大模型为准)
  verdict_strategy?: string;
  // 方案5 串行级联相关
  paddleocr_crop_enabled?: boolean;
  vlm_scope_rules?: string;
  scope_rules?: string;
  scope_rules_apply_to_aide?: boolean;
  merge_scope_rules_into_prompt?: boolean;
  judgement_mode?: 'parallel' | 'serial';
  serial_thresholds?: {
    all: { fake: number; real: number };
    aide: { fake: number; real: number };
    doctamper: { fake: number; real: number };
  };
  post_filter_enabled?: boolean;
  post_filter_mean_threshold?: number;
  post_filter_max_threshold?: number;
}
