import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  ErrorText,
  Field,
  Input,
  Select,
  Table,
  Td,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type { NetworkAllowlistEntry } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";

export function NetworkAllowlistPage() {
  const entries = useLoad(
    () => api.get<NetworkAllowlistEntry[]>("/api/v1/admin/network-allowlist"),
    [],
  );
  const action = useAction();
  const [kind, setKind] = useState<"CIDR" | "HOST">("CIDR");
  const [value, setValue] = useState("");
  const [description, setDescription] = useState("");

  async function add(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post("/api/v1/admin/network-allowlist", {
        kind,
        value,
        description: description || null,
      }),
    );
    if (ok) {
      setValue("");
      setDescription("");
      entries.reload();
    }
  }

  return (
    <>
      <PageTitle title="Network allowlist" />
      <p className="text-muted mb-4 text-sm">
        Q-AI only reaches public addresses by default. Private QA networks
        (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 100.64.0.0/10, fc00::/7)
        must be approved here. Loopback, link-local and cloud-metadata endpoints
        can never be approved. Every change is audited.
      </p>
      <ErrorText>{entries.error ?? action.error}</ErrorText>
      <Table head={["Kind", "Value", "Description", "Approved", ""]}>
        {(entries.data ?? []).map((e) => (
          <tr key={e.id}>
            <Td>{e.kind}</Td>
            <Td className="font-mono">{e.value}</Td>
            <Td>{e.description ?? "—"}</Td>
            <Td>{new Date(e.createdAt).toLocaleString()}</Td>
            <Td>
              <Button
                size="sm"
                variant="ghost"
                disabled={action.busy}
                onClick={() =>
                  void action
                    .run(() =>
                      api.del(`/api/v1/admin/network-allowlist/${e.id}`),
                    )
                    .then(entries.reload)
                }
              >
                Remove
              </Button>
            </Td>
          </tr>
        ))}
      </Table>
      <Card className="mt-4">
        <CardHeader>
          <CardTitle>Approve a private destination</CardTitle>
        </CardHeader>
        <CardContent>
          <form
            className="flex flex-wrap items-end gap-3"
            onSubmit={(e) => void add(e)}
          >
            <Field label="Kind">
              <Select
                value={kind}
                onChange={(e) => setKind(e.target.value as "CIDR" | "HOST")}
              >
                <option value="CIDR">CIDR block</option>
                <option value="HOST">Host name</option>
              </Select>
            </Field>
            <Field
              label="Value"
              hint={
                kind === "CIDR"
                  ? "e.g. 10.20.0.0/16"
                  : "e.g. qa.internal.example.com or *.lab.example.com"
              }
            >
              <Input
                required
                maxLength={255}
                value={value}
                onChange={(e) => setValue(e.target.value)}
              />
            </Field>
            <Field label="Description">
              <Input
                maxLength={500}
                value={description}
                onChange={(e) => setDescription(e.target.value)}
              />
            </Field>
            <Button type="submit" disabled={action.busy}>
              Approve
            </Button>
          </form>
        </CardContent>
      </Card>
    </>
  );
}
