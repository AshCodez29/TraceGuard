import { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { api } from '../api';
import { useAuth } from '../auth/AuthContext';

const Ctx = createContext(null);
export const useProject = () => useContext(Ctx);

export function ProjectProvider({ children }) {
  const { user } = useAuth();
  const [state, setState] = useState({ projects: [], loading: true, error: null });
  const [currentId, setCurrentId] = useState(() => Number(sessionStorage.getItem('tg_project')) || null);
  const reload = useCallback(() => {
    if (!user) return;
    api.projects().then((projects) => setState({ projects, loading: false, error: null }), (error) => setState({ projects: [], loading: false, error }));
  }, [user]);
  useEffect(reload, [reload]);
  const select = (id) => { setCurrentId(id); sessionStorage.setItem('tg_project', String(id)); };
  const project = state.projects.find((p) => p.project_id === currentId) || null;
  return <Ctx.Provider value={{ ...state, project, select, reload }}>{children}</Ctx.Provider>;
}
