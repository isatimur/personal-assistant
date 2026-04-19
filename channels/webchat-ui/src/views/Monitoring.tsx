import { useState, useEffect } from 'react'
import { BarChart, Bar, XAxis, YAxis, Tooltip, ResponsiveContainer, CartesianGrid } from 'recharts'
import { getMetrics, Metrics } from '../api'
import styles from './Monitoring.module.css'

function Card({ label, value }: { label: string; value: number }) {
  return (
    <div className={styles.card}>
      <div className={styles.cardLabel}>{label}</div>
      <div className={styles.cardValue}>{value.toLocaleString()}</div>
    </div>
  )
}

function SkeletonCards() {
  return (
    <>
      <div className={`${styles.skeletonCards} ${styles.skeleton}`}>
        {[0,1,2,3].map(i => (
          <div key={i} className={styles.skeletonCard}>
            <div className={styles.skeletonBar} />
            <div className={styles.skeletonValue} />
          </div>
        ))}
      </div>
      <div className={`${styles.skeletonChartBox} ${styles.skeleton}`}>
        <div className={styles.skeletonChartInner} />
      </div>
    </>
  )
}

export default function Monitoring() {
  const [metrics, setMetrics] = useState<Metrics | null>(null)
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    getMetrics()
      .then(setMetrics)
      .catch(() => {})
      .finally(() => setLoading(false))
  }, [])

  const chartData = metrics ? [
    { name: 'Input', tokens: metrics.inputTokens },
    { name: 'Output', tokens: metrics.outputTokens },
  ] : []

  return (
    <div className={styles.page}>
      <h2 className={styles.title}>Monitoring</h2>
      {loading ? (
        <SkeletonCards />
      ) : metrics ? (
        <>
          <div className={styles.cards}>
            <Card label="Total Tokens" value={metrics.totalTokens} />
            <Card label="Input Tokens" value={metrics.inputTokens} />
            <Card label="Output Tokens" value={metrics.outputTokens} />
            <Card label="Sessions" value={metrics.sessions} />
          </div>
          <div className={styles.chart}>
            <div className={styles.chartTitle}>Token Breakdown</div>
            <ResponsiveContainer width="100%" height={240}>
              <BarChart data={chartData} barCategoryGap="40%">
                <CartesianGrid strokeDasharray="3 3" stroke="rgba(255,255,255,0.05)" vertical={false} />
                <XAxis
                  dataKey="name"
                  axisLine={false}
                  tickLine={false}
                  tick={{ fill: 'var(--muted)', fontSize: 12 }}
                />
                <YAxis
                  axisLine={false}
                  tickLine={false}
                  tick={{ fill: 'var(--muted)', fontSize: 12 }}
                  width={50}
                />
                <Tooltip
                  cursor={{ fill: 'rgba(255,255,255,0.04)' }}
                  contentStyle={{
                    background: 'var(--surface-solid)',
                    border: '1px solid var(--border-strong)',
                    borderRadius: '10px',
                    color: 'var(--text)',
                    fontSize: '13px',
                    boxShadow: '0 8px 24px rgba(0,0,0,0.4)',
                  }}
                  labelStyle={{ color: 'var(--muted)', marginBottom: 4 }}
                />
                <Bar dataKey="tokens" fill="var(--accent)" radius={[6, 6, 0, 0]} />
              </BarChart>
            </ResponsiveContainer>
          </div>
        </>
      ) : (
        <p style={{ color: 'var(--muted)', fontSize: 13 }}>No metrics available yet.</p>
      )}
    </div>
  )
}
