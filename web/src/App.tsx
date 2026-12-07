import { Suspense, lazy, useEffect } from 'react';
import { Navigate, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import { LightLayout, RouteFallback } from './components/LightLayout';
import { Toasts } from './components/Toasts';
import { AuthGate, LoginPage, SsoCallbackPage } from './pages/LoginPage';
import { RecoverPage } from './pages/RecoverPage';
import { ErrorBoundary } from './components/ErrorBoundary';
import { ConfirmHost } from './components/ConfirmDialog';
import { useUi } from './lib/store';
import {
  AdminPage,
  AppsPage,
  ChatPage,
  CommunityPage,
  DashboardPage,
  EcosystemPage,
  HelpCenterPage,
  HistoryPage,
  LogsPage,
  WorkbenchRoute,
  WorkPage,
} from './lib/routes';

const CreatePage = lazy(() => import('./pages/CreatePage').then((m) => ({ default: m.CreatePage })));
const CodeImportDialog = lazy(() => import('./import/CodeImportDialog').then((m) => ({ default: m.CodeImportDialog })));
const DataSourceDialog = lazy(() => import('./components/DataSourceDialog').then((m) => ({ default: m.DataSourceDialog })));

export function App() {
  const navigate = useNavigate();
  const location = useLocation();
  const importOpen = useUi((s) => s.importOpen);
  const sourcesOpen = useUi((s) => s.sourcesOpen);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        if (location.pathname.startsWith('/help')) {
          document.querySelector<HTMLInputElement>('.hc-search-box input')?.focus();
          return;
        }
        navigate('/create');
        setTimeout(() => document.getElementById('home-prompt')?.focus(), 30);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [navigate, location.pathname]);

  return (
    <AuthGate>
      <Routes>
        <Route path="/" element={<Navigate to="/create" replace />} />
        <Route path="/login" element={<LoginPage />} />
        <Route path="/access_token" element={<SsoCallbackPage />} />
        <Route path="/recover" element={<RecoverPage />} />
        <Route
          path="/help"
          element={
            <ErrorBoundary area="帮助中心" page key="help-home">
              <Suspense fallback={<RouteFallback />}>
                <HelpCenterPage />
              </Suspense>
            </ErrorBoundary>
          }
        />
        <Route
          path="/help/:categoryId"
          element={
            <ErrorBoundary area="帮助中心" page key={location.pathname}>
              <Suspense fallback={<RouteFallback />}>
                <HelpCenterPage />
              </Suspense>
            </ErrorBoundary>
          }
        />
        <Route
          path="/help/:categoryId/:slug"
          element={
            <ErrorBoundary area="帮助中心" page key={location.pathname}>
              <Suspense fallback={<RouteFallback />}>
                <HelpCenterPage />
              </Suspense>
            </ErrorBoundary>
          }
        />
        <Route
          path="/apps/:id"
          element={
            <ErrorBoundary area="工作台" page key={location.pathname}>
              <Suspense fallback={<RouteFallback />}>
                <WorkbenchRoute />
              </Suspense>
            </ErrorBoundary>
          }
        />
        <Route element={<LightLayout />}>
          <Route path="/create" element={<CreatePage />} />
          <Route path="/apps" element={<AppsPage />} />
          <Route path="/ecosystem" element={<EcosystemPage />} />
          <Route path="/history" element={<HistoryPage />} />
          <Route path="/community" element={<CommunityPage />} />
          <Route path="/community/:id" element={<WorkPage />} />
          <Route path="/dashboard" element={<DashboardPage />} />
          <Route path="/admin" element={<AdminPage />} />
          <Route path="/logs" element={<LogsPage />} />
          <Route path="/chat/:id" element={<ChatPage />} />
        </Route>
        <Route path="*" element={<Navigate to="/create" replace />} />
      </Routes>
      {importOpen ? (
        <Suspense fallback={null}>
          <CodeImportDialog />
        </Suspense>
      ) : null}
      {sourcesOpen ? (
        <Suspense fallback={null}>
          <DataSourceDialog />
        </Suspense>
      ) : null}
      <ConfirmHost />
      <Toasts />
    </AuthGate>
  );
}
