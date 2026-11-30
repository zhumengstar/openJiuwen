import { getOrFallback } from './request';
import { setSourceAnnotationMax } from '@/components/writingKit/sourceMarkMatcher';

/**
 * 平台契约常量拉取（账9 单源下发通道）——GET /api/platform-caps（PUBLIC，JwtAuthFilter 白名单）。
 * 静默失败 = 保留前端镜像兜底值（与 SDK SourceAnnotationCaps.SOURCE_ANNOTATION_MAX 同步，
 * 见 sourceMarkMatcher.ts 单源注释）。main.tsx 启动即拉（fire-and-forget）：
 * 老 bundle + 新 jar 场景下以服务端下发值为准，防前后端常量漂移。
 */
export function fetchPlatformCaps(): void {
  void getOrFallback<{ sourceAnnotationMax?: number }>('/api/platform-caps', {}).then((caps) => {
    if (typeof caps?.sourceAnnotationMax === 'number' && caps.sourceAnnotationMax >= 1) {
      setSourceAnnotationMax(caps.sourceAnnotationMax);
    }
  });
}
