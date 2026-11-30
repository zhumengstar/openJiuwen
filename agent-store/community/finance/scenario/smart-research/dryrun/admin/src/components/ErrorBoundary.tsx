import { Component, type ReactNode } from 'react';
import { Result, Button } from 'antd';

/**
 * 错误边界 — 单个页面渲染崩溃不影响其他页面。
 * 包裹每个路由页，崩溃时显示友好错误 + 重试。
 */
interface State { hasError: boolean; error?: Error; }

export default class ErrorBoundary extends Component<{ children: ReactNode }, State> {
  state: State = { hasError: false };

  static getDerivedStateFromError(error: Error): State {
    return { hasError: true, error };
  }

  componentDidCatch(error: Error, info: any) {
    console.error('Page render error:', error, info);
  }

  render() {
    if (this.state.hasError) {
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
