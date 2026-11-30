// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
const GRAPH_SIZE = 720;
const CENTER = GRAPH_SIZE / 2;
const ORBIT_RADII = { object: 270, operation: 140 };

export const layoutOntologyGraph = (nodes = []) => {
  const positions = new Map();
  const groups = [
    nodes.filter((node) => node.type === 'operation'),
    nodes.filter((node) => node.type !== 'operation'),
  ];
  groups.forEach((group, groupIndex) => {
    group.forEach((node, index) => {
      const angle = (index / group.length) * Math.PI * 2 - Math.PI / 2;
      const radius = groupIndex === 0 ? ORBIT_RADII.operation : ORBIT_RADII.object;
      positions.set(node.id, {
        x: CENTER + Math.cos(angle) * radius,
        y: CENTER + Math.sin(angle) * radius,
      });
    });
  });
  return {
    positions,
    size: GRAPH_SIZE,
    orbits: Object.entries(ORBIT_RADII).map(([type, radius]) => ({ type, cx: CENTER, cy: CENTER, radius })),
  };
};

export const ontologyEdgePath = (source, target) => {
  const dx = target.x - source.x;
  const dy = target.y - source.y;
  const distance = Math.hypot(dx, dy) || 1;
  const offsetX = dx / distance * 14;
  const offsetY = dy / distance * 14;
  const control = {
    x: (source.x + target.x) / 2 - dy * 0.1,
    y: (source.y + target.y) / 2 + dx * 0.1,
  };
  let angle = Math.atan2(dy, dx) * 180 / Math.PI;
  if (angle > 90) {
    angle -= 180;
  } else if (angle < -90) {
    angle += 180;
  }
  return {
    path: `M ${source.x + offsetX} ${source.y + offsetY} Q ${control.x} ${control.y} ` +
      `${target.x - offsetX} ${target.y - offsetY}`,
    label: {
      x: (source.x + 2 * control.x + target.x) / 4,
      y: (source.y + 2 * control.y + target.y) / 4,
      angle,
    },
  };
};
