/**
 * Agent API wire types, protocol version 1.
 *
 * Mirrors protocol/agent-api.md at the repo root, which is the source of truth.
 * The Java side lives in plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java.
 * Change all three together.
 */

export const PROTOCOL_VERSION = 1;

/** GET /v1/info */
export interface AgentInfo {
  protocol: number;
  agentId: string;
  pluginVersion: string;
  mcVersion: string;
}

/** GET /v1/settings, PUT /v1/settings, `settings` event */
export interface AgentSettings {
  enabled: boolean;
}

export interface AgentConnection {
  online: boolean;
  server: string;
  inQueue: boolean;
  queuePosition: number;
}

export interface AgentPlayer {
  username: string | null;
  dimension: string | null;
  x: number;
  y: number;
  z: number;
  health: number | null;
  food: number | null;
}

/** GET /v1/status, `status` event */
export interface AgentStatus {
  agentId: string;
  moduleEnabled: boolean;
  connection: AgentConnection;
  /** null while not connected to a server. */
  player: AgentPlayer | null;
  /** Current task; always null until task execution exists. */
  task: unknown | null;
}

/** Event names sent on GET /v1/events. */
export type AgentEventName = 'status' | 'settings';
