import { Component, type ReactNode } from 'react';
import { Result, Button } from 'antd';

/**
 * 错误边界 — 单个页面/组件渲染崩溃不影响其他部分。
 * fallback 可选:传入则崩溃时渲染它(用于气泡级降级到 DefaultBubble);不传则渲染 antd Result(页面级)。
 */
interface State { hasError: boolean; error?: Error; }

export default class ErrorBoundary extends Component<{ children: ReactNode; fallback?: ReactNode }, State> {
  state: State = { hasError: false };

  static getDerivedStateFromError(error: Error): State {
    return { hasError: true, error };
  }

  componentDidCatch(error: Error, info: any) {
    console.error('Render error:', error, info);
  }

  render() {
    if (this.state.hasError) {
      if (this.props.fallback) return this.props.fallback;
      return (
        <Result
          status="error"
          title="页面渲染出错"
          subTitle={this.state.error?.message || '未知错误'}
          extra={<Button type="primary" onClick={() => this.setState({ hasError: false, error: undefined })}>重试</Button>}
        />
      );
    }
    return this.props.children;
  }
}
