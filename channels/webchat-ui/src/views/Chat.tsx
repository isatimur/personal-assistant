import { useState, useEffect, useRef, useCallback } from 'react'
import { getSessions } from '../api'
import { getToken } from '../auth'
import styles from './Chat.module.css'

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

// Markdown: fenced code blocks, inline code, bold, italic, newlines
function renderMarkdown(text: string): string {
  let remaining = text.replace(/```([^`]*?)```/gs, (_, inner) => {
    const lang = inner.match(/^[^\n]*/)?.[0]?.trim() ?? ''
    const code = inner.replace(/^[^\n]*\n?/, '')
    const langAttr = lang ? ` data-lang="${escapeHtml(lang)}"` : ''
    return `<pre${langAttr}><code>${escapeHtml(code)}</code></pre>`
  })

  return remaining
    .split(/(<pre[^>]*><code>[\s\S]*?<\/code><\/pre>)/g)
    .map((part, i) => {
      if (i % 2 === 1) return part
      return escapeHtml(part)
        .replace(/`([^`]+)`/g, '<code>$1</code>')
        .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
        .replace(/\*(.+?)\*/g, '<em>$1</em>')
        .replace(/\n/g, '<br/>')
    })
    .join('')
}

interface Msg { role: 'user' | 'bot'; id: number; text: string }
interface Session { id: string; messages: number; lastActivity: number }

function TypingDots() {
  return (
    <div className={styles.typingDots}>
      <span /><span /><span />
    </div>
  )
}

export default function Chat() {
  const [sessions, setSessions] = useState<Session[]>([])
  const [messages, setMessages] = useState<Msg[]>([])
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)
  const [waitingForFirstToken, setWaitingForFirstToken] = useState(false)
  const wsRef = useRef<WebSocket | null>(null)
  const chatRef = useRef<HTMLDivElement>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const botTextRef = useRef('')
  const mountedRef = useRef(true)
  const reconnectTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)

  const scrollToBottom = () => {
    setTimeout(() => { chatRef.current?.scrollTo({ top: chatRef.current.scrollHeight, behavior: 'smooth' }) }, 0)
  }

  const autoResize = () => {
    const el = textareaRef.current
    if (!el) return
    el.style.height = 'auto'
    el.style.height = Math.min(el.scrollHeight, 140) + 'px'
  }

  const connect = useCallback(() => {
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:'
    const token = getToken() ?? ''
    const ws = new WebSocket(`${proto}//${location.host}/chat?token=${token}`)

    ws.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data)
        if (msg.token !== undefined) {
          setWaitingForFirstToken(false)
          botTextRef.current += msg.token
          setMessages(prev => {
            const last = prev[prev.length - 1]
            if (last?.role === 'bot') {
              return [...prev.slice(0, -1), { role: 'bot', id: last.id, text: botTextRef.current }]
            }
            return [...prev, { role: 'bot', id: Date.now(), text: botTextRef.current }]
          })
          scrollToBottom()
        } else if (msg.done) {
          botTextRef.current = ''
          setSending(false)
          setWaitingForFirstToken(false)
        } else if (msg.error) {
          setMessages(prev => [...prev, { role: 'bot', id: Date.now(), text: `Error: ${String(msg.error)}` }])
          setSending(false)
          setWaitingForFirstToken(false)
        }
      } catch {
        setMessages(prev => [...prev, { role: 'bot', id: Date.now(), text: 'Received invalid message from server' }])
        setSending(false)
        setWaitingForFirstToken(false)
      }
    }

    ws.onclose = () => {
      if (mountedRef.current) {
        reconnectTimerRef.current = setTimeout(connect, 2000)
      }
    }
    ws.onerror = () => ws.close()
    wsRef.current = ws
  }, [])

  useEffect(() => {
    mountedRef.current = true
    getSessions().then(setSessions).catch(() => {})
    connect()
    return () => {
      mountedRef.current = false
      if (reconnectTimerRef.current) clearTimeout(reconnectTimerRef.current)
      wsRef.current?.close()
    }
  }, [connect])

  function send() {
    const text = input.trim()
    if (!text || !wsRef.current || wsRef.current.readyState !== WebSocket.OPEN) return
    setMessages(prev => [...prev, { role: 'user', id: Date.now(), text }])
    wsRef.current.send(JSON.stringify({ text }))
    setInput('')
    setSending(true)
    setWaitingForFirstToken(true)
    botTextRef.current = ''
    if (textareaRef.current) textareaRef.current.style.height = 'auto'
    scrollToBottom()
  }

  return (
    <div className={styles.layout}>
      <aside className={styles.sessions}>
        <div className={styles.sessionsHeader}>Sessions</div>
        {sessions.map(s => (
          <div key={s.id} className={styles.sessionItem}>
            <span className={styles.sessionId}>{s.id.replace(/^WEBCHAT:/, '').slice(0, 18)}…</span>
            <span className={styles.sessionMeta}>{s.messages} msgs</span>
          </div>
        ))}
      </aside>
      <div className={styles.chatArea}>
        <div className={styles.messages} ref={chatRef}>
          {messages.map((m) => (
            <div key={m.id} className={`${styles.msg} ${styles[m.role]}`}>
              {m.role === 'bot'
                ? <div dangerouslySetInnerHTML={{ __html: renderMarkdown(m.text) }} />
                : m.text}
              {m.role === 'bot' && sending && m.id === messages[messages.length - 1]?.id && (
                <span className={styles.cursor} />
              )}
            </div>
          ))}
          {waitingForFirstToken && <TypingDots />}
        </div>
        <div className={styles.footer}>
          <textarea
            ref={textareaRef}
            className={styles.input}
            value={input}
            onChange={e => { setInput(e.target.value); autoResize() }}
            onKeyDown={e => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send() } }}
            placeholder="Message… (Shift+Enter for newline)"
            rows={1}
          />
          <button
            className={styles.sendBtn}
            onClick={send}
            disabled={sending}
            aria-label="Send message"
          >
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <line x1="22" y1="2" x2="11" y2="13" />
              <polygon points="22 2 15 22 11 13 2 9 22 2" />
            </svg>
          </button>
        </div>
      </div>
    </div>
  )
}
