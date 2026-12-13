export interface ComputerEntry {
  id: string;
  name: string;
  address: string;
  [key: string]: unknown;
}

export interface DirectoryPayload {
  version: number;
  computers: ComputerEntry[];
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function validateDirectoryPayload(
  raw: unknown,
): { ok: true; data: DirectoryPayload } | { ok: false; message: string } {
  if (!isPlainObject(raw)) {
    return { ok: false, message: "Body must be a JSON object" };
  }

  const { version, computers } = raw;
  if (
    typeof version !== "number" ||
    !Number.isSafeInteger(version) ||
    version < 0
  ) {
    return { ok: false, message: "version must be an integer >= 0" };
  }

  if (!Array.isArray(computers)) {
    return { ok: false, message: "computers must be an array" };
  }

  const seenIds = new Set<string>();
  const validatedComputers: ComputerEntry[] = [];

  for (let i = 0; i < computers.length; i++) {
    const item = computers[i];
    if (!isPlainObject(item)) {
      return { ok: false, message: `computers[${i}] must be an object` };
    }

    const { id, name, address } = item;
    if (typeof id !== "string" || id.trim().length === 0) {
      return {
        ok: false,
        message: `computers[${i}].id must be a non-empty string`,
      };
    }

    if (typeof name !== "string") {
      return { ok: false, message: `computers[${i}].name must be a string` };
    }

    if (typeof address !== "string" || address.trim().length === 0) {
      return {
        ok: false,
        message: `computers[${i}].address must be a non-empty string`,
      };
    }

    if (seenIds.has(id)) {
      return { ok: false, message: `Duplicate computer id: ${id}` };
    }
    seenIds.add(id);

    // Preserve all unknown fields on each computer object for forward compatibility.
    validatedComputers.push({
      ...item,
      id,
      name,
      address,
    });
  }

  return {
    ok: true,
    data: {
      version,
      computers: validatedComputers,
    },
  };
}

export function parseStoredDirectory(directoryJson: string): ComputerEntry[] {
  try {
    const parsed: unknown = JSON.parse(directoryJson);
    if (isPlainObject(parsed) && Array.isArray(parsed.computers)) {
      return parsed.computers as ComputerEntry[];
    }
  } catch {
    // Fall through to empty list if stored JSON is corrupted.
  }
  return [];
}
