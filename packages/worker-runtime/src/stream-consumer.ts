import type { Redis } from "ioredis";
import { DEAD_LETTER_STREAM, MESSAGE_FIELD } from "@qai/contracts";

export interface StreamMessage {
  id: string;
  /** Raw JSON envelope from the MESSAGE_FIELD field; undefined when the entry is malformed. */
  envelope: string | undefined;
}

/**
 * Consumer-group reader for one queue stream. Delivery is at-least-once: entries stay in the
 * pending list until acknowledged, and entries left by crashed consumers are reclaimed with XAUTOCLAIM.
 */
export class StreamConsumer {
  /**
   * @param redis shared connection for non-blocking commands (XACK, XADD, XAUTOCLAIM)
   * @param blockingRedis dedicated connection for XREADGROUP BLOCK, which would otherwise stall every command queued behind it
   */
  constructor(
    private readonly redis: Redis,
    private readonly blockingRedis: Redis,
    readonly stream: string,
    readonly group: string,
    readonly consumer: string,
  ) {}

  /** Creates the consumer group (and stream) if missing. Starts from id 0 so entries written before the group existed are not lost. */
  async ensureGroup(): Promise<void> {
    try {
      await this.redis.call(
        "XGROUP",
        "CREATE",
        this.stream,
        this.group,
        "0",
        "MKSTREAM",
      );
    } catch (err) {
      if (!String(err).includes("BUSYGROUP")) throw err;
    }
  }

  async read(count: number, blockMs: number): Promise<StreamMessage[]> {
    const reply = await this.blockingRedis.call(
      "XREADGROUP",
      "GROUP",
      this.group,
      this.consumer,
      "COUNT",
      String(count),
      "BLOCK",
      String(blockMs),
      "STREAMS",
      this.stream,
      ">",
    );
    return parseXRead(reply);
  }

  /** Reclaims entries idle for at least minIdleMs from any consumer in the group (crash recovery). */
  async claimStale(minIdleMs: number, count: number): Promise<StreamMessage[]> {
    const reply = await this.redis.call(
      "XAUTOCLAIM",
      this.stream,
      this.group,
      this.consumer,
      String(minIdleMs),
      "0-0",
      "COUNT",
      String(count),
    );
    if (!Array.isArray(reply) || !Array.isArray(reply[1])) return [];
    return parseEntries(reply[1]);
  }

  async ack(id: string): Promise<void> {
    await this.redis.call("XACK", this.stream, this.group, id);
  }

  /** Moves a message that can never be processed to the dead-letter stream, then acknowledges it. */
  async deadLetter(message: StreamMessage, reason: string): Promise<void> {
    await this.redis.call(
      "XADD",
      DEAD_LETTER_STREAM,
      "MAXLEN",
      "~",
      "100000",
      "*",
      "sourceStream",
      this.stream,
      "sourceId",
      message.id,
      "reason",
      reason.slice(0, 500),
      MESSAGE_FIELD,
      message.envelope ?? "",
    );
    await this.ack(message.id);
  }
}

/** XREADGROUP reply: [[stream, [[id, [field, value, ...]], ...]]] or null on timeout. */
export function parseXRead(reply: unknown): StreamMessage[] {
  if (!Array.isArray(reply)) return [];
  const out: StreamMessage[] = [];
  for (const streamReply of reply) {
    if (Array.isArray(streamReply) && Array.isArray(streamReply[1]))
      out.push(...parseEntries(streamReply[1]));
  }
  return out;
}

export function parseEntries(entries: unknown[]): StreamMessage[] {
  const out: StreamMessage[] = [];
  for (const entry of entries) {
    if (!Array.isArray(entry) || typeof entry[0] !== "string") continue;
    const fields = Array.isArray(entry[1]) ? (entry[1] as unknown[]) : [];
    let envelope: string | undefined;
    for (let i = 0; i + 1 < fields.length; i += 2) {
      if (fields[i] === MESSAGE_FIELD && typeof fields[i + 1] === "string")
        envelope = fields[i + 1] as string;
    }
    out.push({ id: entry[0], envelope });
  }
  return out;
}
