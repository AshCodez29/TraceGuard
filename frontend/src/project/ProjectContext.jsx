import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { api } from '../api';
import { useAuth } from '../auth/AuthContext';

const Ctx = createContext(null);
export const useProject = () => useContext(Ctx);

export function ProjectProvider({ children }) {
  const { user } = useAuth();
  const [state, setState] = useState({ projects: [], loading: true, error: null });
  const [currentId, setCurrentId] = useState(() => Number(sessionStorage.getItem('tg_project')) || null);
  const loadSequence = useRef(0);
  const reload = useCallback(() => {
    const sequence = ++loadSequence.current;
    if (!user) { sessionStorage.removeItem('tg_project'); setCurrentId(null); setState({ projects: [], loading: false, error: null }); return Promise.resolve([]); }
    setState((old) => ({ ...old, loading: true, error: null }));
    return api.projects().then((projects) => { if (sequence === loadSequence.current) setState({ projects, loading: false, error: null }); return projects; }, (error) => { if (sequence === loadSequence.current) setState({ projects: [], loading: false, error }); throw error; });
  }, [user]);
  useEffect(() => { reload().catch(() => {}); }, [reload]);
  const select = (id) => { setCurrentId(id); sessionStorage.setItem('tg_project', String(id)); };
  const project = state.projects.find((p) => p.project_id === currentId) || null;
  return <Ctx.Provider value={{ ...state, project, select, reload }}>{children}</Ctx.Provider>;
}
