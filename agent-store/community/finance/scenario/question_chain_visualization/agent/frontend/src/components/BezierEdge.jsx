import React from 'react';
import { getBezierPath, EdgeLabelRenderer } from '@xyflow/react';

export default function BezierEdge({
    id,
    sourceX,
    sourceY,
    targetX,
    targetY,
    sourcePosition,
    targetPosition,
    style = {},
    data,
    markerEnd,
}) {
    const [edgePath, labelX, labelY] = getBezierPath({
        sourceX,
        sourceY,
        sourcePosition,
        targetX,
        targetY,
        targetPosition,
    });

    // 只有标签不为空时才渲染标签文字
    const showLabel = data?.label && data.label.trim().length > 0;

    return (
        <>
            <path
                id={id}
                style={style}
                className="react-flow__edge-path"
                d={edgePath}
                markerEnd={markerEnd}
            />
            {showLabel && (
                <EdgeLabelRenderer>
                    <div
                        style={{
                            position: 'absolute',
                            transform: `translate(-50%, -50%) translate(${labelX}px, ${labelY}px)`,
                            fontSize: 12,
                            fontWeight: 500,
                            color: style.stroke || '#abb9d1',
                            background: '#f9f9f9',
                            padding: '2px 8px',
                            borderRadius: 4,
                            pointerEvents: 'all',
                            zIndex: 10,
                            whiteSpace: 'nowrap',
                        }}
                        className="nodrag nopan"
                    >
                        {data.label}
                    </div>
                </EdgeLabelRenderer>
            )}
        </>
    );
}
