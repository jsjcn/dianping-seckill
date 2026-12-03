import { useCallback, useEffect, useState } from 'react';
import { api, problem } from './api';

export function useResource<T>(path: string | null, interval = 0) {
  const [stored, setStored] = useState<{ path: string; value: T }>(); const [error, setError] = useState(''); const [loading, setLoading] = useState(false);
  const [revision, setRevision] = useState(0); const reload = useCallback(() => setRevision(value => value + 1), []);
  useEffect(() => {
    if (!path) return;
    let active = true; let timer: ReturnType<typeof setTimeout>; const controller = new AbortController();
    setLoading(true);
    async function load() {
      try { const result = await api<T>(path!, { signal: controller.signal }); if (active) { setStored({ path: path!, value: result }); setError(''); } }
      catch (failure) { if (active && !controller.signal.aborted) setError(problem(failure)); }
      finally { if (active) { setLoading(false); if (interval) timer = setTimeout(load, interval); } }
    }
    void load(); return () => { active = false; controller.abort(); clearTimeout(timer); };
  }, [path, interval, revision]);
  return { data: stored?.path === path ? stored.value : undefined, error, loading, reload };
}
