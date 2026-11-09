function stableHash(value: string): string {
  let hash = 0x811c9dc5
  for (let i = 0; i < value.length; i += 1) {
    hash ^= value.charCodeAt(i)
    hash = Math.imul(hash, 0x01000193)
  }
  return (hash >>> 0).toString(36)
}

export function buildCardTrackingIds(
  searchId: string,
  name: string,
  code: string | undefined,
  position: number,
): { cardId: string; exposureId: string } {
  const identity = `${searchId}:${code || name}:${position}`
  const cardId = `card-${stableHash(identity)}`
  return {
    cardId,
    exposureId: `exp-${stableHash(`${cardId}:visible-v1`)}`,
  }
}

export function newBusinessFlowId(): string {
  const uuid = globalThis.crypto?.randomUUID?.()
  return uuid ? `flow-${uuid}` : `flow-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`
}
