export interface ConfigBundle {
  desktop: Record<string, unknown>;
  ios: Record<string, unknown>;
  [key: string]: unknown;
}

export interface ConfigPayload {
  version: number;
  config: ConfigBundle;
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function validateConfigPayload(
  raw: unknown,
): { ok: true; data: ConfigPayload } | { ok: false; message: string } {
  if (!isPlainObject(raw)) {
    return { ok: false, message: "Body must be a JSON object" };
  }

  const { version, config } = raw;
  if (
    typeof version !== "number" ||
    !Number.isSafeInteger(version) ||
    version < 0
  ) {
    return { ok: false, message: "version must be an integer >= 0" };
  }

  if (!isPlainObject(config)) {
    return { ok: false, message: "config must be an object" };
  }

  const desktop = config.desktop === undefined ? {} : config.desktop;
  const ios = config.ios === undefined ? {} : config.ios;

  if (!isPlainObject(desktop)) {
    return { ok: false, message: "config.desktop must be an object" };
  }
  if (!isPlainObject(ios)) {
    return { ok: false, message: "config.ios must be an object" };
  }

  // Preserve unknown top-level config sections and keys for forward compatibility.
  return {
    ok: true,
    data: {
      version,
      config: {
        ...config,
        desktop,
        ios,
      },
    },
  };
}

export function parseStoredConfig(configJson: string | null | undefined): ConfigBundle {
  if (typeof configJson === "string" && configJson.length > 0) {
    try {
      const parsed: unknown = JSON.parse(configJson);
      if (isPlainObject(parsed)) {
        const desktop = isPlainObject(parsed.desktop) ? parsed.desktop : {};
        const ios = isPlainObject(parsed.ios) ? parsed.ios : {};
        return {
          ...parsed,
          desktop,
          ios,
        };
      }
    } catch {
      // Fall through to empty config bundle if stored JSON is corrupted.
    }
  }
  return { desktop: {}, ios: {} };
}
