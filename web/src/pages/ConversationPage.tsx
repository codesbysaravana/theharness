import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import SplitWords from '../components/SplitWords';
import StatusMark from '../components/reactbits/StatusMark';
import {
  continueConversation,
  getConversation,
  isTurnLive,
  type Conversation,
  type ConversationTurn
} from '../lib/harness';
import { STATUS_LABEL, STATUS_MARK, fmtClock, fmtDate, fmtDuration, shortId } from '../lib/format';
import { useDocumentTitle } from '../lib/hooks';

const POLL_MS = 1500;
const POLL_GIVE_UP_MS = 5 * 60 * 1000;

function TurnBlock({ turn, index }: { turn: ConversationTurn; index: number }) {
  const live = isTurnLive(turn.status);
  const status = turn.status;
  const took = turn.endedAt ? turn.endedAt - turn.createdAt : undefined;

  return (
    <article className="turn" data-status={status}>
      <header className="turn__head">
        <span className="turn__who">You</span>
        <span className="turn__when">
          {fmtDate(turn.createdAt)} {fmtClock(turn.createdAt)}
        </span>
        <Link className="turn__run" to={`/runs/${turn.runId}`} title="Open this turn's trace">
          trace {shortId(turn.runId)} →
        </Link>
      </header>

      <p className="turn__prompt">{turn.prompt}</p>

      <div className="turn__answer" data-status={status}>
        <div className="turn__answer-head">
          <span className="turn__who turn__who--harness">Harness</span>
          <span className="turn__status" data-status={status}>
            <StatusMark status={STATUS_MARK[status]} size={11} strokeWidth={1.4} strike={false} />
            {STATUS_LABEL[status]}
          </span>
          {took !== undefined ? <span className="turn__took">{fmtDuration(took)}</span> : null}
          <span className="turn__index">turn {index + 1}</span>
        </div>

        {turn.response ? <p className="turn__response">{turn.response}</p> : null}

        {!turn.response && turn.error ? <p className="turn__error">{turn.error}</p> : null}

        {!turn.response && !turn.error && live ? (
          <p className="turn__working">
            <span className="loader" aria-hidden="true">
              <i />
              <i />
              <i />
            </span>
            working on it
          </p>
        ) : null}

        {!turn.response && !turn.error && !live ? (
          <p className="turn__working">No answer was recorded for this turn.</p>
        ) : null}
      </div>
    </article>
  );
}

export default function ConversationPage() {
  const { conversationId } = useParams();
  const [conversation, setConversation] = useState<Conversation | null | undefined>(undefined);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [prompt, setPrompt] = useState('');
  const [sending, setSending] = useState(false);
  const [sendError, setSendError] = useState<string | null>(null);
  const pollingSince = useRef<number>(0);

  useDocumentTitle(conversation ? conversation.title || 'Conversation' : 'Conversation');

  const load = useCallback(async () => {
    if (!conversationId) return;
    try {
      const next = await getConversation(conversationId);
      setConversation(next);
      setLoadError(null);
    } catch (cause) {
      setLoadError(cause instanceof Error ? cause.message : 'Could not read this conversation.');
    }
  }, [conversationId]);

  useEffect(() => {
    setConversation(undefined);
    void load();
  }, [conversationId, load]);

  const hasLiveTurn = Boolean(conversation?.turns.some((turn) => isTurnLive(turn.status)));

  useEffect(() => {
    if (!hasLiveTurn) {
      pollingSince.current = 0;
      return;
    }
    if (pollingSince.current === 0) {
      pollingSince.current = Date.now();
    }
    const id = window.setInterval(() => {
      if (Date.now() - pollingSince.current > POLL_GIVE_UP_MS) {
        window.clearInterval(id);
        return;
      }
      void load();
    }, POLL_MS);
    return () => window.clearInterval(id);
  }, [hasLiveTurn, load]);

  const send = async (event?: { preventDefault: () => void }) => {
    event?.preventDefault();
    const text = prompt.trim();
    if (!text || sending || !conversationId) return;
    setSending(true);
    setSendError(null);
    try {
      await continueConversation(conversationId, text);
      setPrompt('');
      await load();
    } catch (cause) {
      setSendError(cause instanceof Error ? cause.message : 'Could not send that turn.');
    } finally {
      setSending(false);
    }
  };

  if (conversation === undefined) {
    return (
      <div className="run">
        <div className="glass run-head">
          <span className="run-skeleton__label">
            <span className="loader" aria-hidden="true">
              <i />
              <i />
              <i />
            </span>
            Loading this conversation…
          </span>
        </div>
      </div>
    );
  }

  if (conversation === null) {
    return (
      <div className="run">
        <Link to="/conversations" className="back">
          ← All conversations
        </Link>
        <div className="glass notfound">
          <span className="eyebrow">Unknown id</span>
          <div className="notfound__code display shine wipe">No thread</div>
          <p className="notfound__text">
            <SplitWords
              text={`Nothing came back for ${conversationId ?? 'that id'}. It may belong to another account.`}
              delay={120}
            />
          </p>
          <Link to="/conversations" className="notfound__link swap">
            <span className="swap__box">
              <span className="swap__a">← All conversations</span>
              <span className="swap__b">← All conversations</span>
            </span>
          </Link>
        </div>
      </div>
    );
  }

  const turns = conversation.turns;

  return (
    <div className="run conversation">
      <Link to="/conversations" className="back">
        ← All conversations
      </Link>

      <section className="glass run-head">
        <div className="run-head__main">
          <h1 className="run-title display shine wipe">{conversation.title || 'Untitled conversation'}</h1>
          <div className="run-meta">
            <span className="pill pill--mono">
              {turns.length} {turns.length === 1 ? 'turn' : 'turns'}
            </span>
            <span className="pill pill--mono">started {fmtDate(conversation.createdAt)}</span>
            <span className="pill pill--mono run-meta__id">
              conversation {shortId(conversation.conversationId)}
            </span>
          </div>
        </div>
        <div className="run-head__side">
          <span className="conv-live" data-live={hasLiveTurn}>
            <span className="pulse" />
            {hasLiveTurn ? 'working' : 'idle'}
          </span>
        </div>
      </section>

      {loadError ? <div className="run-action-err">{loadError}</div> : null}

      <section className="glass thread">
        {turns.length === 0 ? (
          <div className="state">
            <span className="eyebrow">Empty</span>
            <p className="state__title">This conversation has no turns yet.</p>
            <p className="state__text">Type below and it becomes the first turn.</p>
          </div>
        ) : (
          turns.map((turn, index) => <TurnBlock key={turn.turnId} turn={turn} index={index} />)
        )}
      </section>

      <form className="composer" onSubmit={send}>
        <div className="glass composer__box">
          <textarea
            className="composer__input"
            value={prompt}
            onChange={(event) => setPrompt(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault();
                void send();
              }
            }}
            placeholder={
              turns.length === 0
                ? 'Ask the harness something. This is the first turn of the conversation.'
                : 'Keep going. This turn carries everything above it.'
            }
            aria-label="Next turn"
            rows={2}
            disabled={sending}
          />
          <button className="new-run__btn composer__btn" type="submit" disabled={sending || !prompt.trim()}>
            {sending ? 'sending…' : 'Send'}
          </button>
        </div>
        <div className="composer__hint">
          {sendError ? (
            <span className="composer__err">{sendError}</span>
          ) : (
            <span>Enter sends · Shift+Enter for a new line · every turn is a run you can open</span>
          )}
        </div>
      </form>
    </div>
  );
}
