import { StrictMode, useCallback, useEffect, useReducer, useRef } from 'react';
import { createRoot } from 'react-dom/client';
import { api, onSignedOut } from './api';
import { ChatList } from './ChatList';
import { ChatView } from './ChatView';
import { Login } from './Login';
import { navigate, useRoute } from './router';
import { connect, initial, reduce } from './stream';
import './styles.css';

function App() {
  const route = useRoute();
  const [state, dispatch] = useReducer(reduce, initial);
  const signedIn = route.name !== 'login';
  const openChat = route.name === 'chat' && route.id !== 'new' ? route.id : null;
  const openRef = useRef(openChat);
  openRef.current = openChat;

  useEffect(() => onSignedOut(() => navigate('/app/login', true)), []);

  const loadList = useCallback(async () => {
    dispatch({ type: 'list', chats: await api.chats(false) });
  }, []);

  const loadThread = useCallback(async () => {
    const id = openRef.current;
    if (!id) return;
    const thread = await api.thread(id);
    if (openRef.current === id) dispatch({ type: 'thread', thread });
  }, []);

  // A list change arrives once per message; read the list at most every 300 ms.
  const listTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const listSoon = useCallback(() => {
    if (listTimer.current) return;
    listTimer.current = setTimeout(() => {
      listTimer.current = undefined;
      loadList().catch(() => undefined);
    }, 300);
  }, [loadList]);

  useEffect(() => {
    if (!signedIn) return;
    loadList().catch(() => undefined);
    return connect({
      event: dispatch,
      listChanged: listSoon,
      resync: () => {
        loadList().catch(() => undefined);
        loadThread().catch(() => undefined);
      },
      // The stream would not open: a 401 from /me signs out; otherwise the stream retries.
      broken: () => {
        api.me().catch(() => undefined);
      },
    });
  }, [signedIn, loadList, loadThread, listSoon]);

  useEffect(() => {
    if (!openChat) dispatch({ type: 'thread', thread: null });
  }, [openChat]);

  async function signOut() {
    await api.logout().catch(() => undefined);
    navigate('/app/login', true);
  }

  if (route.name === 'login') return <Login onSignedIn={() => navigate('/app/', true)} />;
  if (route.name === 'chat') {
    return (
      <ChatView
        key={route.id}
        id={route.id}
        thread={state.thread}
        row={state.chats.find((c) => c.id === route.id)}
        reload={loadThread}
        add={(message) => dispatch({ type: 'message', message })}
      />
    );
  }
  return <ChatList chats={state.chats} loaded={state.chatsLoaded} onSignOut={signOut} />;
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
