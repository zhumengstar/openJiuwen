import React from 'react';
import { BrowserRouter, Routes, Route, Navigate } from 'react-router-dom';
import MainLayout from './layouts/MainLayout';
import Dashboard from './pages/Dashboard';
import PortfolioList from './pages/Portfolio/PortfolioList';
import PortfolioForm from './pages/Portfolio/PortfolioForm';
import PortfolioDetail from './pages/Portfolio/PortfolioDetail';
import TransactionList from './pages/Transaction/TransactionList';
import TransactionForm from './pages/Transaction/TransactionForm';
import ValuationList from './pages/Valuation/ValuationList';
import ReconciliationList from './pages/Reconciliation/ReconciliationList';
import PositionRecon from './pages/Reconciliation/PositionRecon';
import PensionPaymentList from './pages/PensionPayment/PensionPaymentList';
import PensionPaymentForm from './pages/PensionPayment/PensionPaymentForm';
import ReportCenter from './pages/ReportCenter';
import Login from './pages/Login';
import UserManagement from './pages/UserManagement';
import InstructionList from './pages/Instruction/InstructionList';
import authService from './services/authService';

// 受保护的路由组件
const ProtectedRoute: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  if (!authService.isLoggedIn()) {
    return <Navigate to="/login" replace />;
  }
  return <>{children}</>;
};

const AppRoutes: React.FC = () => {
  return (
    <BrowserRouter>
      <Routes>
        {/* 登录页 - 公开访问 */}
        <Route path="/login" element={<Login />} />
        
        {/* 受保护的路由 */}
        <Route
          path="/"
          element={
            <ProtectedRoute>
              <MainLayout />
            </ProtectedRoute>
          }
        >
          <Route index element={<Dashboard />} />
          
          {/* Portfolio Routes */}
          <Route path="portfolios" element={<PortfolioList />} />
          <Route path="portfolios/new" element={<PortfolioForm />} />
          <Route path="portfolios/:id" element={<PortfolioDetail />} />
          <Route path="portfolios/:id/edit" element={<PortfolioForm />} />
          
          {/* Transaction Routes */}
          <Route path="transactions" element={<TransactionList />} />
          <Route path="transactions/new" element={<TransactionForm />} />
          
          {/* Valuation Routes */}
          <Route path="valuations" element={<ValuationList />} />
          
          {/* Reconciliation Routes */}
          <Route path="reconciliations" element={<ReconciliationList />} />
          
          {/* 三方对账 - 头寸核对（子菜单） */}
          <Route path="reconciliations/position" element={<PositionRecon />} />
          
          {/* Pension Payment Routes */}
          <Route path="pension-payments" element={<PensionPaymentList />} />
          <Route path="pension-payments/new" element={<PensionPaymentForm />} />
          
          {/* Report Routes */}
          <Route path="reports" element={<ReportCenter />} />
          
          {/* 用户管理 */}
          <Route path="users" element={<UserManagement />} />
          
          {/* 指令管理 */}
          <Route path="instructions" element={<InstructionList />} />
        </Route>
      </Routes>
    </BrowserRouter>
  );
};

export default AppRoutes;
