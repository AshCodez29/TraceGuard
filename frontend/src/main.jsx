import React from 'react';
import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router-dom';
import { AuthProvider } from './auth/AuthContext';
import { ProjectProvider } from './project/ProjectContext';
import { ToastProvider } from './components/ui';
import App from './App';
import './styles.css';
createRoot(document.getElementById('root')).render(
  <BrowserRouter><AuthProvider><ProjectProvider><ToastProvider><App /></ToastProvider></ProjectProvider></AuthProvider></BrowserRouter>
);
