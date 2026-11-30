// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useEffect, useState } from 'react';

export default function useReasoningPlayback(steps, active = true) {
  const [playback, setPlayback] = useState(null);
  const visibleSteps = playback?.steps || steps;
  const cursor = playback?.cursor ?? steps.length - 1;
  const playing = Boolean(playback?.playing);

  useEffect(() => {
    if (!active || !playing) {
      return undefined;
    }
    const timer = window.setInterval(() => {
      setPlayback((current) => {
        if (!current?.playing) {
          return current;
        }
        const next = Math.min(current.cursor + 1, current.steps.length - 1);
        return { ...current, cursor: next, playing: next < current.steps.length - 1 };
      });
    }, 1200);
    return () => window.clearInterval(timer);
  }, [active, playing]);

  return {
    steps: visibleSteps,
    cursor,
    playing,
    following: playback === null,
    pause: () => setPlayback({ steps: visibleSteps, cursor, playing: false }),
    play: () => setPlayback({
      steps: visibleSteps,
      cursor: cursor >= visibleSteps.length - 1 ? 0 : Math.max(0, cursor),
      playing: visibleSteps.length > 1,
    }),
    seek: (position) => setPlayback({
      steps: visibleSteps,
      cursor: Math.max(0, Math.min(position, visibleSteps.length - 1)),
      playing: false,
    }),
    follow: () => setPlayback(null),
    replay: () => setPlayback({ steps, cursor: 0, playing: steps.length > 1 }),
  };
}
