import { lazy, Suspense } from 'react';
import { ReactLenis } from 'lenis/react';
import { Route, Routes } from 'react-router-dom';
import Shell from './components/Shell';
import ConversationPage from './pages/ConversationPage';
import ConversationsPage from './pages/ConversationsPage';
import RunPage from './pages/RunPage';
import TracePage from './pages/TracePage';
import RunsPage from './pages/RunsPage';
import NotFoundPage from './pages/NotFoundPage';
import SignInPage from './pages/SignInPage';

// The landing page is its own chunk: GSAP and ScrollTrigger load with it and
// never reach the console bundle. It sits outside Shell, so it is not behind
// the auth gate.
const LandingPage = lazy(() => import('./pages/landing/LandingPage'));

const boot = <div style={{ minHeight: '100vh', background: '#050506' }} />;

export default function App() {
  return (
    <ReactLenis root options={{ lerp: 0.09, wheelMultiplier: 1, smoothWheel: true, touchMultiplier: 1.4 }}>
      <Routes>
        <Route
          path="/"
          element={
            <Suspense fallback={boot}>
              <LandingPage />
            </Suspense>
          }
        />
        <Route element={<Shell />}>
          <Route path="conversations" element={<ConversationsPage />} />
          <Route path="conversations/:conversationId" element={<ConversationPage />} />
          <Route path="runs" element={<RunsPage />} />
          <Route path="runs/:runId" element={<RunPage />} />
          <Route path="trace" element={<TracePage />} />
          <Route path="*" element={<NotFoundPage />} />
        </Route>
        <Route path="signin" element={<SignInPage />} />
      </Routes>
    </ReactLenis>
  );
}
