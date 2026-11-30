import React, { useEffect, useCallback, useState, useRef } from 'react';
import {
    ReactFlow,
    Background,
    Controls,
    MiniMap,
    Position,
    applyNodeChanges,
    applyEdgeChanges,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import dagre from 'dagre';

import FlowNode from './FlowNode';
import DetailDrawer from './DetailDrawer';
import BezierEdge from './BezierEdge';

const NODE_WIDTH = 280;
const NODE_HEIGHT = 100;
const EXPANDED_NODE_HEIGHT = 220;
const ROOT_WIDTH = 350;
const END_WIDTH = 260;

const nodeTypes = { customNode: FlowNode };
const edgeTypes = { bezier: BezierEdge };

function runDagreLayout(nodes, edges, expandedNodeId = null) {
    const g = new dagre.graphlib.Graph();
    g.setGraph({
        rankdir: 'LR',
        ranksep: 250,
        nodesep: 80,
        edgesep: 40,
        align: 'UL',
    });
    g.setDefaultEdgeLabel(() => ({}));

    // 所有节点都参与 dagre 布局（包括结束节点）
    nodes.forEach((node) => {
        const width = node.data?.is_root ? ROOT_WIDTH
            : node.data?.is_end ? END_WIDTH
            : NODE_WIDTH;
        const height = node.id === expandedNodeId ? EXPANDED_NODE_HEIGHT : NODE_HEIGHT;
        g.setNode(node.id, { width, height });
    });

    edges.forEach((edge) => {
        g.setEdge(edge.source, edge.target);
    });

    dagre.layout(g);

    const positions = new Map();
    const rootNode = nodes.find((n) => n.data?.is_root);
    const rootId = rootNode?.id;

    // 收集所有子节点 dagreY，计算整体垂直中心
    const allChildYs = [];
    nodes.forEach((node) => {
        const dagreNode = g.node(node.id);
        if (!dagreNode) return;
        const width = node.data?.is_root ? ROOT_WIDTH
            : node.data?.is_end ? END_WIDTH
            : NODE_WIDTH;
        const height = node.id === expandedNodeId ? EXPANDED_NODE_HEIGHT : NODE_HEIGHT;
        const x = dagreNode.x - width / 2;
        const y = dagreNode.y - height / 2;
        positions.set(node.id, { x, y });

        if (!node.data?.is_root && !node.data?.is_end) {
            allChildYs.push(dagreNode.y);
        }
    });

    if (allChildYs.length > 0) {
        const minY = Math.min(...allChildYs);
        const maxY = Math.max(...allChildYs);
        const overallCenterY = (minY + maxY) / 2;

        // 根节点居中
        if (rootId) {
            const rootPos = positions.get(rootId);
            if (rootPos) {
                const rootHeight = rootId === expandedNodeId ? EXPANDED_NODE_HEIGHT : NODE_HEIGHT;
                rootPos.y = overallCenterY - rootHeight / 2;
            }
        }

        // 每个深度只有 1 个节点时，也居中（按边关系计算深度，不依赖 dagre rank）
        const depthMap = new Map();
        const parentMap = new Map();
        edges.forEach((edge) => {
            parentMap.set(edge.target, edge.source);
        });

        // 根节点（无入边）深度 = 0
        nodes.forEach((node) => {
            if (!parentMap.has(node.id)) {
                depthMap.set(node.id, 0);
            }
        });

        // 传播深度
        let changed = true;
        while (changed) {
            changed = false;
            nodes.forEach((node) => {
                if (depthMap.has(node.id) || node.data?.is_end) return;
                const parent = parentMap.get(node.id);
                if (parent && depthMap.has(parent)) {
                    depthMap.set(node.id, depthMap.get(parent) + 1);
                    changed = true;
                }
            });
        }

        const depthGroups = new Map();
        nodes.forEach((node) => {
            if (node.data?.is_root || node.data?.is_end) return;
            const depth = depthMap.get(node.id);
            if (depth === undefined) return;
            if (!depthGroups.has(depth)) {
                depthGroups.set(depth, []);
            }
            depthGroups.get(depth).push({
                nodeId: node.id,
                height: node.id === expandedNodeId ? EXPANDED_NODE_HEIGHT : NODE_HEIGHT,
            });
        });

        depthGroups.forEach((items) => {
            if (items.length === 1) {
                const pos = positions.get(items[0].nodeId);
                if (pos) {
                    pos.y = overallCenterY - items[0].height / 2;
                }
            }
        });
    }

    return positions;
}

/**
 * 问题链可视化 —— React Flow 画布 + dagre 布局 + 右侧详情抽屉
 */
export default function ProblemChain({ nodes, taskId, taskStatus, onNodeUpdate }) {
    const [selectedNodeId, setSelectedNodeId] = useState(null);
    const [expandedNodeId, setExpandedNodeId] = useState(null);
    const [rfNodes, setRfNodes] = useState([]);
    const [rfEdges, setRfEdges] = useState([]);
    const reactFlowInstance = useRef(null);

    const handleOpenDetail = useCallback((nodeId) => {
        setSelectedNodeId(nodeId);
        setExpandedNodeId(nodeId);
    }, []);

    const handleNodeExpand = useCallback((nodeId) => {
        setExpandedNodeId((prev) => (prev === nodeId ? null : nodeId));
    }, []);

    const handleCloseDetail = useCallback(() => {
        setSelectedNodeId(null);
    }, []);

    const handleNodeSelect = useCallback((nodeId) => {
        setSelectedNodeId(nodeId);
        setExpandedNodeId(nodeId);
    }, []);

    const handleExplore = useCallback((nodeId) => {
        // FlowNode 点击深入探索时，保持抽屉打开，由 DetailDrawer 执行实际 API 调用
        setSelectedNodeId(nodeId);
    }, []);

    // 核心：当 nodes prop 变化时，用 useEffect 重新计算布局和状态
    useEffect(() => {
        if (!nodes || nodes.length === 0) {
            setRfNodes([]);
            setRfEdges([]);
            return;
        }

        const rfNodesDraft = nodes.map((node) => ({
            id: node.id,
            type: 'customNode',
            position: { x: 0, y: 0 },
            data: {
                question: node.question,
                status: node.status,
                conclusion: node.conclusion,
                knowledge_gap: node.knowledge_gap,
                gap_description: node.gap_description,
                sources: node.sources,
                is_root: node.is_root,
                is_end: node.is_end,
                edge_label: node.edge_label,
                expanded: node.id === expandedNodeId,
                selected: node.id === expandedNodeId,
                onOpenDetail: handleOpenDetail,
                onExplore: handleExplore,
                onNodeExpand: handleNodeExpand,
            },
            sourcePosition: Position.Right,
            targetPosition: Position.Left,
        }));

        const rfEdgesDraft = [];
        nodes.forEach((node) => {
            // 结束节点不通过 parent_id 创建连线
            if (node.is_end) return;
            if (node.parent_id) {
                const edgeLabel = node.edge_label || '';
                rfEdgesDraft.push({
                    id: `e-${node.parent_id}-${node.id}`,
                    source: node.parent_id,
                    target: node.id,
                    type: 'bezier',
                    animated: node.status === 'searching' || node.status === 'analyzing',
                    data: { label: edgeLabel, status: node.status },
                    style: {
                        stroke: node.status === 'completed' ? '#059669'
                            : node.status === 'inconclusive' ? '#d97706'
                                : node.status === 'ended' ? '#9ca3af'
                                    : '#94a3b8',
                        strokeWidth: 2,
                        strokeDasharray: (node.status === 'pending' || node.status === 'ended') ? '5,5' : 'none',
                    },
                });
            }
        });

        // 为结束节点创建从叶子节点（没有子节点的普通节点）到结束节点的连线
        const endNodes = nodes.filter((n) => n.is_end);
        if (endNodes.length > 0) {
            // 找叶子节点：不是根节点、不是结束节点、没有其他节点以它为 parent
            const parentIdSet = new Set(nodes.filter((n) => n.parent_id).map((n) => n.parent_id));
            const leafNodes = nodes.filter((n) => !n.is_root && !n.is_end && !parentIdSet.has(n.id));

            for (const endNode of endNodes) {
                for (const leaf of leafNodes) {
                    rfEdgesDraft.push({
                        id: `e-${leaf.id}-${endNode.id}`,
                        source: leaf.id,
                        target: endNode.id,
                        type: 'bezier',
                        animated: false,
                        data: { label: '综合', status: 'completed' },
                        style: {
                            stroke: '#1570EF',
                            strokeWidth: 1.5,
                            strokeDasharray: '6,4',
                        },
                    });
                }
            }
        }

        const positions = runDagreLayout(rfNodesDraft, rfEdgesDraft, expandedNodeId);
        const positionedNodes = rfNodesDraft.map((node) => ({
            ...node,
            position: positions.get(node.id) || { x: 0, y: 0 },
        }));

        setRfNodes(positionedNodes);
        setRfEdges(rfEdgesDraft);

        // dagre 布局完成后自动适应视图：展开时聚焦到展开节点，否则整体适应
        requestAnimationFrame(() => {
            if (!reactFlowInstance.current) return;
            if (expandedNodeId) {
                reactFlowInstance.current.fitView({
                    nodes: [{ id: expandedNodeId }],
                    padding: 0.25,
                    duration: 400,
                    minZoom: 0.4,
                    maxZoom: 1.2,
                });
            } else {
                reactFlowInstance.current.fitView({
                    padding: { left: 0.05, right: 0.15, top: 0.05, bottom: 0.05 },
                    duration: 300,
                });
            }
        });
    }, [nodes, handleOpenDetail, expandedNodeId, handleNodeExpand]);

    const onNodesChange = useCallback((changes) => {
        setRfNodes((nds) => applyNodeChanges(changes, nds));
    }, []);

    const onEdgesChange = useCallback((changes) => {
        setRfEdges((eds) => applyEdgeChanges(changes, eds));
    }, []);

    const onNodeDragStop = useCallback((event, node) => {
        setRfNodes((currentNodes) => {
            const currentEdges = rfEdges;
            const positions = runDagreLayout(currentNodes, currentEdges);
            const dagrePos = positions.get(node.id);
            if (!dagrePos) return currentNodes;

            const dx = node.position.x - dagrePos.x;
            const dy = node.position.y - dagrePos.y;

            return currentNodes.map((n) => {
                const pos = positions.get(n.id);
                if (!pos) return n;
                return {
                    ...n,
                    position: {
                        x: pos.x + dx,
                        y: pos.y + dy,
                    },
                };
            });
        });
    }, [rfEdges]);

    const onInit = useCallback((instance) => {
        reactFlowInstance.current = instance;
    }, []);

    const selectedNode = selectedNodeId
        ? nodes.find((n) => n.id === selectedNodeId)
        : null;

    // 最小化 / 全屏状态
    const [isMinimized, setIsMinimized] = useState(false);
    const [isFullscreen, setIsFullscreen] = useState(false);

    if (!nodes || nodes.length === 0) {
        return (
            <div className="chain-container">
                <div className="empty-state">
                    <div className="empty-state-icon">&#128269;</div>
                    <p>输入研究话题，开始深度探索</p>
                </div>
            </div>
        );
    }

    // 计算画布高度
    const canvasHeight = isFullscreen ? 'calc(100vh - 80px)' : 640;

    return (
        <div
            className="chain-container"
            style={isFullscreen ? {
                position: 'fixed',
                inset: 0,
                zIndex: 999,
                borderRadius: 0,
                height: '100vh',
                width: '100vw',
                maxWidth: '100vw',
            } : {
                height: isMinimized ? 'auto' : 700,
                position: 'relative',
                overflow: 'visible',
                transition: 'height 0.3s ease',
            }}
        >
            {/* 标题栏 + 最小化/全屏按钮 */}
            <div className="chain-header">
                <h3 className="chain-title">问题链</h3>
                <div className="chain-header-actions">
                    {!isMinimized && (
                        <button
                            className="chain-header-btn"
                            title="最小化"
                            onClick={() => setIsMinimized(true)}
                        >
                            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                <line x1="5" y1="12" x2="19" y2="12"></line>
                            </svg>
                        </button>
                    )}
                    {isMinimized && (
                        <button
                            className="chain-header-btn"
                            title="恢复"
                            onClick={() => setIsMinimized(false)}
                        >
                            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                <polyline points="15 3 21 3 21 9"></polyline>
                                <polyline points="9 21 3 21 3 15"></polyline>
                                <line x1="21" y1="3" x2="14" y2="10"></line>
                                <line x1="3" y1="21" x2="10" y2="14"></line>
                            </svg>
                        </button>
                    )}
                    {!isMinimized && (
                        !isFullscreen ? (
                            <button
                                className="chain-header-btn"
                                title="全屏"
                                onClick={() => {
                                    setIsFullscreen(true);
                                    setIsMinimized(false);
                                }}
                            >
                                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                    <polyline points="15 3 21 3 21 9"></polyline>
                                    <polyline points="9 21 3 21 3 15"></polyline>
                                    <line x1="21" y1="3" x2="14" y2="10"></line>
                                    <line x1="3" y1="21" x2="10" y2="14"></line>
                                </svg>
                            </button>
                        ) : (
                            <button
                                className="chain-header-btn"
                                title="退出全屏"
                                onClick={() => setIsFullscreen(false)}
                            >
                                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                    <polyline points="4 14 10 14 10 20"></polyline>
                                    <polyline points="20 10 14 10 14 4"></polyline>
                                    <line x1="14" y1="10" x2="21" y2="3"></line>
                                    <line x1="3" y1="21" x2="10" y2="14"></line>
                                </svg>
                            </button>
                        )
                    )}
                </div>
            </div>

            {/* 画布区域 —— 最小化时隐藏 */}
            {!isMinimized && (
                <div style={{ width: '100%', height: canvasHeight }}>
                    <ReactFlow
                        nodes={rfNodes}
                        edges={rfEdges}
                        onNodesChange={onNodesChange}
                        onEdgesChange={onEdgesChange}
                        onNodeDragStop={onNodeDragStop}
                        nodeTypes={nodeTypes}
                        edgeTypes={edgeTypes}
                        onInit={onInit}
                        attributionPosition="bottom-right"
                        minZoom={0.3}
                        maxZoom={1.5}
                        defaultEdgeOptions={{
                            type: 'bezier',
                            style: { strokeWidth: 2 },
                        }}
                    >
                        <Background color="#e2e8f0" gap={20} size={1} />
                        <Controls />
                        <MiniMap
                            nodeStrokeWidth={3}
                            zoomable
                            pannable
                        />
                    </ReactFlow>
                </div>
            )}

            {/* 详情抽屉 */}
            {selectedNode && (
                <DetailDrawer
                    node={selectedNode}
                    onClose={handleCloseDetail}
                    onNodeUpdate={onNodeUpdate}
                    nodes={nodes}
                    taskId={taskId}
                    taskStatus={taskStatus}
                    onNodeSelect={handleNodeSelect}
                />
            )}
        </div>
    );
}
