import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';

import '@fontsource-variable/inter';
import '@fontsource-variable/jetbrains-mono';
import 'lenis/dist/lenis.css';

import './styles/tokens.css';
import './styles/motion.css';
import './styles/shell.css';
import './styles/runs.css';
import './styles/run.css';
import './styles/trace.css';
import './styles/conversations.css';
import './styles/signin.css';

import App from './App';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <BrowserRouter>
      <App />
    </BrowserRouter>
  </StrictMode>
);
