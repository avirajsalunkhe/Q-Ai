import { useMemo, useState, type ReactNode } from "react";
import { ArrowDown, ArrowUp, ChevronLeft, ChevronRight } from "lucide-react";
import { Button } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/empty-state";
import { ErrorText } from "@/components/ui/form";
import { cn } from "@/lib/utils";

export interface Column<T> {
  key: string;
  header: string;
  render: (row: T) => ReactNode;
  /** Makes the column sortable (on the rows currently shown). */
  sortValue?: (row: T) => string | number;
  className?: string;
}

export interface DataTableProps<T> {
  caption: string;
  columns: Column<T>[];
  rows: readonly T[] | null;
  rowKey: (row: T) => string;
  loading?: boolean;
  error?: string | null;
  empty: { title: string; description?: ReactNode; action?: ReactNode };
  onRowClick?: (row: T) => void;
  selectedKey?: string | null;
  footer?: ReactNode;
}

/**
 * Accessible table with loading, error and empty states. Sorting applies to the loaded rows; paging is
 * server-side through <Pagination>. Clickable rows are focusable and react to Enter/Space.
 */
export function DataTable<T>({
  caption,
  columns,
  rows,
  rowKey,
  loading,
  error,
  empty,
  onRowClick,
  selectedKey,
  footer,
}: DataTableProps<T>) {
  const [sort, setSort] = useState<{ key: string; dir: 1 | -1 } | null>(null);
  const sorted = useMemo(() => {
    if (!rows) return [];
    const col = sort && columns.find((c) => c.key === sort.key);
    if (!col?.sortValue || !sort) return rows;
    const value = col.sortValue;
    return [...rows].sort((a, b) => {
      const x = value(a);
      const y = value(b);
      return (x < y ? -1 : x > y ? 1 : 0) * sort.dir;
    });
  }, [rows, sort, columns]);

  if (error) return <ErrorText>{error}</ErrorText>;
  if (!rows && loading) return <TableSkeleton />;
  if (rows && rows.length === 0)
    return (
      <EmptyState
        title={empty.title}
        description={empty.description}
        action={empty.action}
      />
    );

  return (
    <div className="space-y-2">
      <div className="overflow-x-auto rounded-md border border-border">
        <table
          className={cn("w-full text-left text-sm", loading && "opacity-60")}
          aria-busy={loading}
        >
          <caption className="sr-only">{caption}</caption>
          <thead className="border-b border-border bg-background text-xs uppercase text-muted">
            <tr>
              {columns.map((c) => {
                const active = sort?.key === c.key;
                return (
                  <th
                    key={c.key}
                    scope="col"
                    className={cn("px-3 py-2 font-semibold", c.className)}
                    aria-sort={
                      active
                        ? sort.dir === 1
                          ? "ascending"
                          : "descending"
                        : undefined
                    }
                  >
                    {c.sortValue ? (
                      <button
                        type="button"
                        className="inline-flex items-center gap-1 uppercase hover:text-foreground focus-visible:outline-2 focus-visible:outline-primary"
                        onClick={() =>
                          setSort(
                            active && sort.dir === 1
                              ? { key: c.key, dir: -1 }
                              : { key: c.key, dir: 1 },
                          )
                        }
                      >
                        {c.header}
                        {active &&
                          (sort.dir === 1 ? (
                            <ArrowUp className="size-3" aria-hidden />
                          ) : (
                            <ArrowDown className="size-3" aria-hidden />
                          ))}
                      </button>
                    ) : (
                      c.header
                    )}
                  </th>
                );
              })}
            </tr>
          </thead>
          <tbody className="divide-y divide-border bg-card">
            {sorted.map((row) => {
              const key = rowKey(row);
              return (
                <tr
                  key={key}
                  tabIndex={onRowClick ? 0 : undefined}
                  aria-selected={onRowClick ? selectedKey === key : undefined}
                  onClick={onRowClick ? () => onRowClick(row) : undefined}
                  onKeyDown={
                    onRowClick
                      ? (e) => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            onRowClick(row);
                          }
                        }
                      : undefined
                  }
                  className={cn(
                    onRowClick &&
                      "cursor-pointer hover:bg-background focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-primary",
                    selectedKey === key && "bg-primary/5",
                  )}
                >
                  {columns.map((c) => (
                    <td
                      key={c.key}
                      className={cn("px-3 py-2 align-top", c.className)}
                    >
                      {c.render(row)}
                    </td>
                  ))}
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {footer}
    </div>
  );
}

function TableSkeleton() {
  return (
    <div role="status" aria-label="Loading" className="space-y-2">
      {[0, 1, 2, 3].map((i) => (
        <div key={i} className="h-8 animate-pulse rounded bg-border/60" />
      ))}
    </div>
  );
}

/** Server-side pagination controls for {items, page, size, total} responses (page is 0-based). */
export function Pagination({
  page,
  size,
  total,
  onPage,
}: {
  page: number;
  size: number;
  total: number;
  onPage: (page: number) => void;
}) {
  const pages = Math.max(1, Math.ceil(total / size));
  if (total <= size) return null;
  return (
    <nav
      aria-label="Pagination"
      className="flex items-center justify-end gap-2 text-sm"
    >
      <span className="text-muted">
        {page * size + 1}-{Math.min(total, (page + 1) * size)} of {total}
      </span>
      <Button
        variant="outline"
        size="sm"
        disabled={page === 0}
        onClick={() => onPage(page - 1)}
        aria-label="Previous page"
      >
        <ChevronLeft className="size-4" aria-hidden />
      </Button>
      <span aria-current="page">
        Page {page + 1} of {pages}
      </span>
      <Button
        variant="outline"
        size="sm"
        disabled={page + 1 >= pages}
        onClick={() => onPage(page + 1)}
        aria-label="Next page"
      >
        <ChevronRight className="size-4" aria-hidden />
      </Button>
    </nav>
  );
}
