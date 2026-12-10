import { useState } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { ErrorText, Input, Table, Td } from "@/components/ui/form";
import { api } from "@/lib/session";
import type { AuditEvent, Page } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

const PAGE_SIZE = 50;

export function AuditTab({ project }: TabProps) {
  const [action, setAction] = useState("");
  const [filter, setFilter] = useState("");
  const [page, setPage] = useState(0);
  const events = useLoad(() => {
    const query = new URLSearchParams({
      page: String(page),
      size: String(PAGE_SIZE),
    });
    if (filter) query.set("action", filter);
    return api.get<Page<AuditEvent>>(
      `/api/v1/projects/${project.id}/audit?${query.toString()}`,
    );
  }, [project.id, filter, page]);
  const pages = events.data
    ? Math.max(1, Math.ceil(events.data.total / PAGE_SIZE))
    : 1;

  return (
    <div className="space-y-3">
      <form
        className="flex gap-2"
        onSubmit={(e) => {
          e.preventDefault();
          setPage(0);
          setFilter(action.trim());
        }}
      >
        <Input
          className="max-w-72"
          placeholder="Filter by action, e.g. credential.reveal"
          value={action}
          onChange={(e) => setAction(e.target.value)}
        />
        <Button type="submit" variant="outline">
          Filter
        </Button>
      </form>
      <ErrorText>{events.error}</ErrorText>
      <Table
        head={["Time", "Action", "Outcome", "Actor", "Resource", "Details"]}
      >
        {(events.data?.items ?? []).map((e) => (
          <tr key={e.id}>
            <Td className="whitespace-nowrap">
              {new Date(e.occurredAt).toLocaleString()}
            </Td>
            <Td>{e.action}</Td>
            <Td>
              <Badge tone={e.outcome === "SUCCESS" ? "success" : "danger"}>
                {e.outcome}
              </Badge>
            </Td>
            <Td>
              {e.actor.type}
              {e.actor.id ? ` ${e.actor.id.slice(0, 8)}…` : ""}
            </Td>
            <Td>
              {e.resourceType} {e.resourceId?.slice(0, 8)}
            </Td>
            <Td className="max-w-80 truncate font-mono text-xs">
              {e.details ? JSON.stringify(e.details) : ""}
            </Td>
          </tr>
        ))}
      </Table>
      <div className="flex items-center gap-2 text-sm">
        <Button
          size="sm"
          variant="outline"
          disabled={page === 0}
          onClick={() => setPage((p) => p - 1)}
        >
          Previous
        </Button>
        <span>
          Page {page + 1} of {pages}
        </span>
        <Button
          size="sm"
          variant="outline"
          disabled={page + 1 >= pages}
          onClick={() => setPage((p) => p + 1)}
        >
          Next
        </Button>
      </div>
    </div>
  );
}
