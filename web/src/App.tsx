import { ReactLenis } from 'lenis/react';
import { Navigate, Route, Routes } from 'react-router-dom';
import Shell from './components/Shell';
import RunPage from './pages/RunPage';
import RunsPage from './pages/RunsPage';
import NotFoundPage from './pages/NotFoundPage';
import SignInPage from './pages/SignInPage';

export default function App() {
  return (
    <ReactLenis root options={{ lerp: 0.09, wheelMultiplier: 1, smoothWheel: true, touchMultiplier: 1.4 }}>
      <Routes>
        <Route element={<Shell />}>
          <Route index element={<Navigate to="/runs" replace />} />
          <Route path="runs" element={<RunsPage />} />
          <Route path="runs/:runId" element={<RunPage />} />
          <Route path="*" element={<NotFoundPage />} />
        </Route>
        <Route path="signin" element={<SignInPage />} />
      </Routes>
    </ReactLenis>
  );
}
