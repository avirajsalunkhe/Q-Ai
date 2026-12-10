/**
 * Hand-written SVG/HTML charts (no chart library). Colors come from CSS roles in index.css: results use
 * the fixed status palette and are always labelled (legend + text), magnitudes use the single series hue.
 * Every chart offers its numbers as a table, and marks have hover/focus tooltips.
 */
import { useState, type ReactNode } from "react";
import type { ResultCounts, TrendDay } from "@/lib/types";
import { formatNumber, percent } from "@/lib/format";
import { cn } from "@/lib/utils";

export interface Segment {
  key: string;
  label: string;
  value: number;
  /** CSS color (a var(--color-…) role). */
  color: string;
}

export const RESULT_COLORS = {
  passed: "var(--color-status-good)",
  failed: "var(--color-status-critical)",
  flaky: "var(--color-status-warning)",
  error: "var(--color-status-serious)",
  skipped: "var(--color-status-neutral)",
} as const;

/** Result counts as ordered segments (error and timed-out are reported together). */
export function resultSegments(c: ResultCounts): Segment[] {
  return [
    {
      key: "passed",
      label: "Passed",
      value: c.passed,
      color: RESULT_COLORS.passed,
    },
    {
      key: "failed",
      label: "Failed",
      value: c.failed,
      color: RESULT_COLORS.failed,
    },
    {
      key: "flaky",
      label: "Flaky",
      value: c.flaky,
      color: RESULT_COLORS.flaky,
    },
    {
      key: "error",
      label: "Error / timeout",
      value: c.error + c.timedOut,
      color: RESULT_COLORS.error,
    },
    {
      key: "skipped",
      label: "Skipped",
      value: c.skipped,
      color: RESULT_COLORS.skipped,
    },
  ];
}

/** Legend entries for result charts (independent of the data). */
export const RESULT_LEGEND = resultSegments({
  total: 0,
  passed: 0,
  failed: 0,
  skipped: 0,
  flaky: 0,
  error: 0,
  timedOut: 0,
});

export function Legend({
  items,
}: {
  items: Pick<Segment, "key" | "label" | "color">[];
}) {
  return (
    <ul
      className="flex flex-wrap gap-x-4 gap-y-1 text-xs text-muted"
      aria-label="Legend"
    >
      {items.map((i) => (
        <li key={i.key} className="flex items-center gap-1.5">
          <span
            aria-hidden
            className="inline-block size-2.5 rounded-sm"
            style={{ background: i.color }}
          />
          {i.label}
        </li>
      ))}
    </ul>
  );
}

/** Collapsible table view of a chart's numbers. */
export function ChartTable({
  caption,
  headers,
  rows,
}: {
  caption: string;
  headers: string[];
  rows: (string | number)[][];
}) {
  return (
    <details className="text-xs">
      <summary className="cursor-pointer text-muted hover:text-foreground">
        Show as table
      </summary>
      <table className="mt-2 w-full text-left">
        <caption className="sr-only">{caption}</caption>
        <thead className="text-muted">
          <tr>
            {headers.map((h) => (
              <th key={h} scope="col" className="py-1 pr-3 font-medium">
                {h}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => (
            <tr key={String(r[0])} className="border-t border-border">
              {r.map((v, i) => (
                <td key={i} className="py-1 pr-3 tabular-nums">
                  {typeof v === "number" ? formatNumber(v) : v}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </details>
  );
}

/**
 * One 100%-stacked horizontal bar (thin, rounded ends, 2px surface gaps between segments).
 * Zero-value segments are omitted from the bar but kept in the legend.
 */
export function StackedBar({
  segments,
  label,
}: {
  segments: Segment[];
  label: string;
}) {
  const [hover, setHover] = useState<string | null>(null);
  const total = segments.reduce((s, x) => s + x.value, 0);
  const visible = segments.filter((s) => s.value > 0);
  const active = visible.find((s) => s.key === hover);
  return (
    <div className="space-y-1">
      <div
        className="flex h-3 w-full gap-[2px] overflow-hidden rounded bg-border/50"
        role="img"
        aria-label={`${label}: ${segments.map((s) => `${s.label} ${s.value}`).join(", ")}`}
      >
        {visible.map((s) => (
          <div
            key={s.key}
            tabIndex={0}
            onMouseEnter={() => setHover(s.key)}
            onMouseLeave={() => setHover(null)}
            onFocus={() => setHover(s.key)}
            onBlur={() => setHover(null)}
            className="h-full first:rounded-l last:rounded-r focus-visible:outline-2 focus-visible:outline-primary"
            style={{
              width: `${(s.value / total) * 100}%`,
              background: s.color,
            }}
          />
        ))}
      </div>
      <p className="h-4 text-xs text-muted" aria-live="polite">
        {active
          ? `${active.label}: ${formatNumber(active.value)} (${percent(active.value, total)}%)`
          : ""}
      </p>
    </div>
  );
}

/** Horizontal bars for one measure across categories (single hue, value labels in text ink). */
export function BarList({
  items,
  caption,
}: {
  items: { key: string; label: string; value: number }[];
  caption: string;
}) {
  const max = Math.max(1, ...items.map((i) => i.value));
  return (
    <div className="space-y-2">
      <ul className="space-y-1.5" aria-label={caption}>
        {items.map((i) => (
          <li
            key={i.key}
            className="grid grid-cols-[minmax(6rem,9rem)_1fr_auto] items-center gap-2 text-xs"
          >
            <span className="truncate text-muted" title={i.label}>
              {i.label}
            </span>
            <span
              className="h-2.5 rounded-r bg-transparent"
              title={`${i.label}: ${formatNumber(i.value)}`}
            >
              <span
                className="block h-full rounded-r"
                style={{
                  width: `${(i.value / max) * 100}%`,
                  background: "var(--color-series-1)",
                }}
              />
            </span>
            <span className="tabular-nums">{formatNumber(i.value)}</span>
          </li>
        ))}
      </ul>
      <ChartTable
        caption={caption}
        headers={["Category", "Count"]}
        rows={items.map((i) => [i.label, i.value])}
      />
    </div>
  );
}

/** A labelled 0-100% indicator; null = nothing to measure yet. */
export function Meter({
  label,
  value,
  detail,
}: {
  label: string;
  value: number | null;
  detail: ReactNode;
}) {
  return (
    <div className="space-y-1">
      <div className="flex justify-between text-xs">
        <span className="font-medium">{label}</span>
        <span className="tabular-nums text-muted">
          {value === null ? "n/a" : `${value}%`}
        </span>
      </div>
      <div
        className="h-2 rounded bg-border/60"
        role="meter"
        aria-label={label}
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={value ?? undefined}
        aria-valuetext={value === null ? "not measurable yet" : `${value}%`}
      >
        {value !== null && (
          <div
            className="h-full rounded-r"
            style={{
              width: `${Math.max(value, 0)}%`,
              background: "var(--color-series-1)",
            }}
          />
        )}
      </div>
      <p className="text-xs text-muted">{detail}</p>
    </div>
  );
}

const TREND_SERIES = [
  { key: "passed", label: "Passed", color: RESULT_COLORS.passed },
  { key: "failed", label: "Failed", color: RESULT_COLORS.failed },
  {
    key: "other",
    label: "Flaky, skipped, error",
    color: RESULT_COLORS.skipped,
  },
] as const;

/** Daily stacked columns of test results with a hover/focus tooltip per day. */
export function TrendColumns({ days }: { days: TrendDay[] }) {
  const [active, setActive] = useState<number | null>(null);
  const totals = days.map(
    (d) => d.passed + d.failed + d.skipped + d.flaky + d.otherResults,
  );
  const max = Math.max(1, ...totals);
  const width = 600;
  const height = 160;
  const pad = { top: 8, bottom: 20, left: 32 };
  const plotH = height - pad.top - pad.bottom;
  const step = (width - pad.left) / Math.max(1, days.length);
  const barW = Math.max(2, Math.min(28, step - 4));
  const y = (v: number) => pad.top + plotH - (v / max) * plotH;
  const day = active === null ? null : days[active];

  return (
    <div className="space-y-2">
      <Legend items={TREND_SERIES.map((s) => ({ ...s }))} />
      <div className="relative">
        <svg
          viewBox={`0 0 ${width} ${height}`}
          className="h-44 w-full"
          role="img"
          aria-label="Daily test results"
        >
          <line
            x1={pad.left}
            x2={width}
            y1={y(0)}
            y2={y(0)}
            stroke="var(--color-border)"
          />
          <line
            x1={pad.left}
            x2={width}
            y1={y(max)}
            y2={y(max)}
            stroke="var(--color-border)"
            strokeDasharray="2 4"
          />
          <text
            x={pad.left - 4}
            y={y(max) + 4}
            textAnchor="end"
            className="fill-muted text-[10px]"
          >
            {formatNumber(max)}
          </text>
          <text
            x={pad.left - 4}
            y={y(0) + 4}
            textAnchor="end"
            className="fill-muted text-[10px]"
          >
            0
          </text>
          {days.map((d, i) => {
            const x = pad.left + i * step + (step - barW) / 2;
            const parts = [
              { v: d.passed, color: RESULT_COLORS.passed },
              { v: d.failed, color: RESULT_COLORS.failed },
              { v: d.skipped + d.flaky + d.otherResults, color: RESULT_COLORS.skipped },
            ];
            const other = d.skipped + d.flaky + d.otherResults;
            let acc = 0;
            return (
              <g
                key={d.date}
                tabIndex={0}
                role="button"
                aria-label={`${d.date}: ${d.passed} passed, ${d.failed} failed, ${other} other`}
                onMouseEnter={() => setActive(i)}
                onMouseLeave={() => setActive(null)}
                onFocus={() => setActive(i)}
                onBlur={() => setActive(null)}
                className="outline-none"
              >
                <rect
                  x={pad.left + i * step}
                  y={pad.top}
                  width={step}
                  height={plotH}
                  fill="transparent"
                />
                {parts.map(({ v, color }, k) => {
                  if (v <= 0) return null;
                  const top = y(acc + v);
                  const h = y(acc) - top - (acc > 0 ? 2 : 0);
                  acc += v;
                  return (
                    <rect
                      key={k}
                      x={x}
                      y={top}
                      width={barW}
                      height={Math.max(1, h)}
                      rx={2}
                      fill={color}
                    />
                  );
                })}
                {active === i && (
                  <rect
                    x={x - 2}
                    y={pad.top}
                    width={barW + 4}
                    height={plotH}
                    fill="none"
                    stroke="var(--color-primary)"
                    strokeWidth={1}
                    rx={3}
                  />
                )}
                {(i === 0 ||
                  i === days.length - 1 ||
                  i % Math.ceil(days.length / 7) === 0) && (
                  <text
                    x={x + barW / 2}
                    y={height - 6}
                    textAnchor="middle"
                    className="fill-muted text-[10px]"
                  >
                    {d.date.slice(5)}
                  </text>
                )}
              </g>
            );
          })}
        </svg>
        {day && (
          <div
            className="pointer-events-none absolute top-0 rounded border border-border bg-card px-2 py-1 text-xs shadow"
            style={{
              left: `${Math.min(80, ((active ?? 0) / Math.max(1, days.length)) * 100)}%`,
            }}
          >
            <p className="font-medium">{day.date}</p>
            <p>Passed {day.passed}</p>
            <p>Failed {day.failed}</p>
            <p>Other {day.skipped + day.flaky + day.otherResults}</p>
          </div>
        )}
      </div>
      <ChartTable
        caption="Daily test results"
        headers={[
          "Day",
          "Passed",
          "Failed",
          "Skipped",
          "Flaky",
          "Error/timeout",
          "Jobs",
          "Tokens",
        ]}
        rows={days.map((d) => [
          d.date,
          d.passed,
          d.failed,
          d.skipped,
          d.flaky,
          d.otherResults,
          d.jobsCreated,
          d.totalTokens,
        ])}
      />
    </div>
  );
}

/** Headline number tile. */
export function StatTile({
  label,
  value,
  detail,
  className,
}: {
  label: string;
  value: ReactNode;
  detail?: ReactNode;
  className?: string;
}) {
  return (
    <div
      className={cn("rounded-lg border border-border bg-card p-4", className)}
    >
      <p className="text-xs font-medium text-muted">{label}</p>
      <p className="mt-1 text-2xl font-semibold tabular-nums">{value}</p>
      {detail && <div className="mt-1 text-xs text-muted">{detail}</div>}
    </div>
  );
}

/** Daily columns for one measure (single hue, no legend: the section title names it). */
export function DailyColumns({
  points,
  label,
  format = formatNumber,
}: {
  points: { date: string; value: number }[];
  label: string;
  format?: (n: number) => string;
}) {
  const [active, setActive] = useState<number | null>(null);
  const max = Math.max(1, ...points.map((p) => p.value));
  const total = points.reduce((a, p) => a + p.value, 0);
  const width = 600;
  const height = 100;
  const step = width / Math.max(1, points.length);
  const barW = Math.max(2, Math.min(24, step - 3));
  const current = active === null ? undefined : points[active];
  return (
    <div className="space-y-1">
      <p className="h-4 text-xs text-muted" aria-live="polite">
        {current ? `${current.date}: ${format(current.value)}` : `Total ${format(total)}`}
      </p>
      <svg
        viewBox={`0 0 ${width} ${height}`}
        className="h-24 w-full"
        role="img"
        aria-label={`${label} per day, total ${format(total)}`}
      >
        <line x1={0} x2={width} y1={height - 1} y2={height - 1} stroke="var(--color-border)" />
        {points.map((p, i) => {
          const h = (p.value / max) * (height - 6);
          return (
            <g
              key={p.date}
              tabIndex={0}
              role="button"
              aria-label={`${p.date}: ${format(p.value)}`}
              onMouseEnter={() => setActive(i)}
              onMouseLeave={() => setActive(null)}
              onFocus={() => setActive(i)}
              onBlur={() => setActive(null)}
              className="outline-none"
            >
              <rect x={i * step} y={0} width={step} height={height} fill="transparent" />
              {p.value > 0 && (
                <rect
                  x={i * step + (step - barW) / 2}
                  y={height - 1 - h}
                  width={barW}
                  height={h}
                  rx={2}
                  fill="var(--color-series-1)"
                  opacity={active === null || active === i ? 1 : 0.5}
                />
              )}
            </g>
          );
        })}
      </svg>
    </div>
  );
}