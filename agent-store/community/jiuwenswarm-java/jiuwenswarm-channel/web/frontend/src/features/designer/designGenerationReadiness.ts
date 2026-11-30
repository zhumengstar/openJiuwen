// Generation-slot readiness for Design, shared by the landing gate and the
// canvas node actions. Kept in one place so a node refused by "regenerate"
// reports exactly the wording the landing page uses.

import i18n from '../../i18n';
import type { GenerationSlot } from '../settings/modules/agent/generationModels';

export type GenerationKind = 'image' | 'video';

const SLOT: Record<GenerationKind, GenerationSlot> = {
  image: 'visual_gen',
  video: 'video_gen',
};

function asConfigBoolean(value: unknown): boolean {
  return value === true || String(value ?? '').trim().toLowerCase() === 'true';
}

function isGenerationSlotConfigured(
  config: Readonly<Record<string, unknown>>,
  slot: GenerationSlot,
): boolean {
  const base = String(config[`${slot}_api_base`] ?? '').trim();
  const key = String(config[`${slot}_api_key`] ?? '').trim();
  return base.length > 0 && key.length > 0;
}

function isGenerationSlotReady(
  config: Readonly<Record<string, unknown>>,
  slot: GenerationSlot,
): boolean {
  return asConfigBoolean(config[`${slot}_enabled`]) && isGenerationSlotConfigured(config, slot);
}

/**
 * Why Design cannot generate this media kind, or null when the slot is switched
 * on and configured. Reads the same `config.get` fields the Settings page shows.
 *
 * <p>The Java backend reuses the video slot's base/key for images when the
 * visual slot is entirely blank (see {@code DesignerServerConfiguration}), so an
 * unconfigured visual slot does not block image generation when video is
 * ready.</p>
 */
export function generationProblemFromConfig(
  config: Readonly<Record<string, unknown>>,
  kind: GenerationKind,
): string | null {
  const slot = SLOT[kind];
  if (kind === 'image' && !isGenerationSlotConfigured(config, slot)
      && isGenerationSlotReady(config, 'video_gen')) {
    return null;
  }
  if (!asConfigBoolean(config[`${slot}_enabled`])) {
    return i18n.t(`designer.models.${kind}Off`);
  }
  if (!isGenerationSlotConfigured(config, slot)) {
    return i18n.t(`designer.models.${kind}Missing`);
  }
  return null;
}
