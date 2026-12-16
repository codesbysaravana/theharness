import { useCallback, useEffect, useMemo, useState, type CSSProperties, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import SplitWords from '../components/SplitWords';
import StatusMark from '../components/reactbits/StatusMark';
import { useAuth } from '../lib/auth';
import { isTurnLive, listConversations, startConversation, type ConversationSummary } from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtAgo, shortId } from '../lib/format';
import { useDocumentTitle, useNow } from '../lib/hooks';

/**
 * The threads, newest activity first. Each row is a conversation, not a run: opening one takes you
 * to the place where you keep typing, which is the whole point of the page.
 */
export default function ConversationsPage() {
  useDocumentTitle('Conversations');

  const navigate = useNavigate();
  const auth = useAuth();
  const now = useNow(5000);
  const [conversations, setConversations] = useState<ConversationSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [prompt, setPrompt] = useState('');
  const [starting, setStarting] = useState(false);
  const [startError, setStartError] = useState<string | null>(null);

  const reload = useCallback(async () => {
    setLoadError(null);
    try {
      setConversations(await listConversations());
    } catch (cause) {
      setLoadError(cause instanceof Error ? cause.message : 'Failed to load conversations.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void reload();
  }, [auth.email, reload]);

  const start = async (event: FormEvent) => {
    event.preventDefault();
    const trimmed = prompt.trim();
    if (!trimmed || starting) return;
    setStarting(true);
    setStartError(null);
    try {
      const { conversationId } = await startConversation(trimmed);
      setPrompt('');
      navigate(`/conversations/${conversationId}`);
    } catch (cause) {
      setStartError(cause instanceof Error ? cause.message : 'Could not start a conversation.');
      setStarting(false);
    }
  };

  const liveCount = useMemo(
    () => conversations.filter((c) => isTurnLive(c.lastStatus)).length,
    [conversations]
  );

  return (
    <div className="page">
      <div className="glass runs-panel">
        <div className="page-head">
          <div>
            <h1 className="display shine wipe">Conversations</h1>
            <p className="page-head__sub">
              <SplitWords
                delay={140}
                text={
                  loading
                    ? 'Reading the threads from the harness.'
                    : `Every thread you have going, newest first. Open one and keep typing: the next turn carries what came before it. ${liveCount} still working.`
                }
              />
            </p>
          </div>
          <div className="page-head__meta">
            <b>{conversations.length}</b>
            <span>threads on this machine</span>
          </div>
        </div>

        <form className="new-run" onSubmit={start}>
          <input
            className="new-run__input"
            value={prompt}
            onChange={(event) => setPrompt(event.target.value)}
            placeholder="Start a conversation. This first message becomes its title."
            aria-label="Start a new conversation"
            disabled={starting}
          />
          <button className="new-run__btn" type="submit" disabled={starting || !prompt.trim()}>
            {starting ? 'opening…' : 'Start'}
          </button>
        </form>
        {startError ? <div className="new-run__err">{startError}</div> : null}

        {loadError ? (
          <div className="state state--error" role="alert">
            <span className="eyebrow">Server</span>
            <p className="state__title">The conversation list did not come back.</p>
            <p className="state__text">{loadError}</p>
            <button
              type="button"
              className="state__btn swap"
              onClick={() => {
                setLoading(true);
                void reload();
              }}
            >
              <span className="swap__box">
                <span className="swap__a">Try again</span>
                <span className="swap__b">Try again</span>
              </span>
            </button>
          </div>
        ) : loading ? (
          <div className="convs">
            {Array.from({ length: 5 }, (_, index) => (
              <div className="row-skel" key={index} style={{ '--i': index } as CSSProperties} />
            ))}
          </div>
        ) : conversations.length === 0 ? (
          <div className="state">
            <span className="eyebrow">Nothing yet</span>
            <p className="state__title">No conversation has been started on this machine.</p>
            <p className="state__text">
              Ask something above. The first message becomes the title, and every later message you send
              from that thread carries the turns before it.
            </p>
          </div>
        ) : (
          <div className="convs">
            <div className="convs__head">
              <span>Conversation</span>
              <span className="r">Turns</span>
              <span>Status</span>
              <span className="r hide-md">Last active</span>
            </div>

            {conversations.map((conversation, index) => {
              const status = conversation.lastStatus ?? 'COMPLETED';
              return (
                <Link
                  className="conv-row stagger"
                  key={conversation.conversationId}
                  to={`/conversations/${conversation.conversationId}`}
                  title={conversation.lastPrompt || conversation.title}
                  style={{ '--i': Math.min(index, 12) } as CSSProperties}
                >
                  <span className="conv-row__id">
                    <span className="conv-row__title">
                      {conversation.title || 'Untitled conversation'}
                    </span>
                    <span className="conv-row__sub">
                      <span>{shortId(conversation.conversationId)}</span>
                      {conversation.turnCount === 0 ? <span>no turns yet</span> : null}
                    </span>
                  </span>

                  <span className="cell r">{conversation.turnCount}</span>

                  <span className="conv-row__status" data-status={status}>
                    <StatusMark status={STATUS_MARK[status]} size={11} strokeWidth={1.4} strike={false} />
                    {STATUS_LABEL[status]}
                  </span>

                  <span className="cell cell--faint r hide-md">{fmtAgo(conversation.updatedAt, now)}</span>
                </Link>
              );
            })}

            <div className="convs__foot">
              <span>
                Runs started before conversations existed are still listed on their own.
              </span>
              <Link to="/runs" className="convs__link">
                Every run →
              </Link>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
