import type { Queue } from "./generated/contracts.js";
import { readSchemaFile } from "./schemas.js";

interface StreamsDocument {
  queues: Record<Queue, { stream: string; consumerGroup: string }>;
  deadLetterStream: string;
  eventStream: string;
  messageField: string;
}

const doc = readSchemaFile<StreamsDocument>("streams.json");

export const QUEUES: readonly Queue[] = Object.freeze(
  Object.keys(doc.queues) as Queue[],
);
export const DEAD_LETTER_STREAM = doc.deadLetterStream;
export const EVENT_STREAM = doc.eventStream;
/** Name of the stream entry field holding the JSON envelope. */
export const MESSAGE_FIELD = doc.messageField;

export function queueStream(queue: Queue): {
  stream: string;
  consumerGroup: string;
} {
  const entry = doc.queues[queue];
  if (!entry) throw new Error(`Unknown queue: ${queue}`);
  return entry;
}
