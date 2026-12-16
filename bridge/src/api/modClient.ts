// The dedicated backend and the earlier extension transport both bind every command to a single process.
const port = Number(process.env.PHOTON_MCP_PORT ?? process.env.MC_MCP_PORT ?? 19878);
if (!Number.isSafeInteger(port) || port < 1 || port > 65535) throw new Error("Invalid Photon MCP port");
export const legacy = process.env.PHOTON_MCP_PORT === undefined && process.env.MC_MCP_PORT !== undefined;

type ModStatus = {
    type: string;
    port: number;
    instanceId: string;
    instanceGuard: boolean;
    pid: number;
};

async function probePort(expectedPort: number): Promise<ModStatus | null> {
    try {
        const response = await fetch("http://127.0.0.1:" + expectedPort + "/api/status", {
            signal: AbortSignal.timeout(2500), redirect: "error",
        });
        if (!response.ok) return null;
        const status = await response.json() as ModStatus;
        return status?.type === (legacy ? "minecraft-mod" : "photon-mcp") && status.port === expectedPort ? status : null;
    } catch {
        return null;
    }
}

const SCREENSHOT_ERRORS = {
    invalidRegion: "region must be game, editor or scene",
    invalidSize: "maxSize must be a positive 32-bit integer",
    missingProject: "projectId is required for editor and scene captures",
    unavailableView: "Project view is unavailable",
    hiddenView: "Capture requires a visible region in the active project tab",
    invalidBounds: "Project capture bounds are invalid",
} as const;

type BoundInstance = ModStatus;

function hasIdentity(status: ModStatus): status is BoundInstance {
  return typeof status.instanceId === "string" && status.instanceId.length > 0
    && Number.isSafeInteger(status.pid) && status.pid > 0;
}

function sameInstance(first: BoundInstance, second: BoundInstance): boolean {
  return first.port === second.port && first.instanceId === second.instanceId && first.pid === second.pid;
}

export class ModClient {
  private binding: BoundInstance | null = null;
  private observed: BoundInstance | null = null;
  private issue: string | null = null;
  private invalidated = false;
  private needsControl = false;
  private modAlive = false;
  private observation = 0;
  private lastObserved = 0;
  private selection = 0;

  get connected(): boolean {
    return this.binding !== null && this.modAlive && !this.invalidated;
  }

  getStatus() {
    return {
      connected: this.connected,
      port: this.binding?.port ?? null,
      backend: legacy ? "extension" : "photon",
      instanceId: this.binding?.instanceId ?? null,
      pid: this.binding?.pid ?? null,
      candidate: this.observed && (!this.binding || !sameInstance(this.binding, this.observed))
        ? { port: this.observed.port, instanceId: this.observed.instanceId, pid: this.observed.pid }
        : null,
      issue: this.issue,
      needsControl: this.needsControl,
    };
  }

  async discover(): Promise<BoundInstance | null> {
    const binding = this.binding;
    return this.observe(binding, probePort(port));
  }

  private async observe(binding: BoundInstance | null, probe: Promise<ModStatus | null>): Promise<BoundInstance | null> {
    const observation = ++this.observation;
    const selection = this.selection;
    const status = await probe;
    if (selection !== this.selection) return null;
    if (this.binding !== binding) {
      if (!binding && status && hasIdentity(status) && this.binding
        && status.instanceGuard === true && sameInstance(this.binding, status) && !this.invalidated) return this.binding;
      return null;
    }
    if (observation < this.lastObserved) {
      return binding && status && hasIdentity(status) && status.instanceGuard === true
        && sameInstance(binding, status) && !this.invalidated ? binding : null;
    }
    this.lastObserved = observation;
    if (status && (!hasIdentity(status) || status.instanceGuard !== true || (binding && !sameInstance(binding, status)))) {
      this.invalidated = binding !== null;
      this.modAlive = false;
      this.observed = hasIdentity(status) && status.instanceGuard === true ? status : null;
      this.issue = this.observed
        ? "Photon instance replaced. Confirm candidate.instanceId with photon_status(selectInstanceId), then photon_enter_control_mode."
        : "Photon runtime lacks protected instance identity. Upgrade the Photon runtime before connecting.";
      return null;
    }
    if (observation === this.observation || (!binding && status)) {
      this.observed = status && hasIdentity(status) ? status : null;
      this.modAlive = status !== null && !this.invalidated;
      if (!this.invalidated) this.issue = status ? null : "Photon runtime is temporarily unreachable.";
    }
    if (!status || !hasIdentity(status) || this.invalidated) return null;
    this.binding ??= status;
    return this.binding;
  }

  async checkAlive(): Promise<boolean> {
    return (await this.discover()) !== null;
  }

  async selectInstance(instanceId: string): Promise<void> {
    const previous = this.binding;
    const port = previous?.port ?? this.observed?.port;
    if (port === undefined) throw new Error("Call photon_status to discover the candidate first.");
    const status = await probePort(port);
    if (this.binding !== previous) throw new Error("Photon selection changed. Check status again.");
    if (!status || !hasIdentity(status) || status.instanceGuard !== true || status.instanceId !== instanceId) {
      throw new Error("Requested instance is not available on the selected port. Check status again.");
    }
    this.selection++;
    this.binding = status;
    this.observed = status;
    this.invalidated = false;
    this.modAlive = true;
    this.issue = null;
    this.needsControl = true;
  }

  async captureTarget(): Promise<BoundInstance> {
    const target = this.binding ?? await this.discover();
    if (!target) throw new Error(this.issue ?? "Photon runtime is not connected.");
    this.assertTarget(target);
    return target;
  }

  private assertTarget(target: BoundInstance): void {
    if (this.binding !== target || this.invalidated) {
      throw new Error(this.issue ?? "Photon selection changed. Check status before sending another command.");
    }
  }

  async sendCommand(method: string, params?: Record<string, unknown>, target?: BoundInstance): Promise<unknown> {
    target ??= await this.captureTarget();
    this.assertTarget(target);
    if (this.needsControl && method !== "enter_control_mode") {
      throw new Error("Enter control mode explicitly after selecting the Minecraft instance.");
    }
    const result = await this.request(target, "/api/bound/cmd", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ...params, cmd: method }),
    });
    this.assertTarget(target);
    if (method === "enter_control_mode" && (result as { control_mode?: boolean } | null)?.control_mode === true) {
      this.needsControl = false;
    }
    return result;
  }

  private async request(target: BoundInstance, path: string, options: RequestInit = {}): Promise<unknown> {
    this.assertTarget(target);
    const observation = ++this.observation;
    try {
      const headers = new Headers(options.headers);
      headers.set("X-MCP-Instance-Id", target.instanceId);
      const resp = await fetch(`http://127.0.0.1:${target.port}${path}`, {
        ...options,
        signal: AbortSignal.timeout(20000),
        headers,
        redirect: "error",
      });
      this.assertTarget(target);
      if (resp.status === 409 || resp.status === 404) {
        this.invalidated = true;
        this.modAlive = false;
        this.issue = resp.status === 409
          ? "Photon instance rejected this request. Check status and explicitly select the instance."
          : "Minecraft server lacks the protected endpoint. Check status and upgrade the Photon runtime if needed.";
        throw new Error(this.issue);
      }
      if (!resp.ok) {
        throw new Error(`Mod returned ${resp.status}: ${await resp.text()}`);
      }
      const result: unknown = await resp.json();
      this.assertTarget(target);
      if (observation === this.observation) {
        this.modAlive = true;
        this.issue = null;
      }
      return result;
    } catch (error) {
      if (error instanceof TypeError && this.binding === target && !this.invalidated && observation === this.observation) {
        this.modAlive = false;
        this.issue = "Minecraft connection failed. The current instance binding is retained.";
      }
      throw error;
    }
  }

    async screenshot(params: Record<string, unknown> = {}): Promise<unknown> {
        const target = await this.captureTarget();
        const capture = await this.resolveScreenshotParams(params, target);
        const query = new URLSearchParams(Object.entries(capture).map(([key, value]): [string, string] => [key, String(value)]));
        return this.request(target, `/api/bound/screenshot?${query}`);
    }

    async screenshotToFile(params: Record<string, unknown>): Promise<unknown> {
        const target = await this.captureTarget();
        const capture = await this.resolveScreenshotParams(params, target);
        return this.sendCommand("screenshot_to_file", {...capture, path: params.path}, target);
    }

    private async resolveScreenshotParams(params: Record<string, unknown>, target: BoundInstance): Promise<Record<string, unknown>> {
        const region = params.region ?? "game";
        if (region !== "game" && region !== "editor" && region !== "scene") {
            throw new Error(SCREENSHOT_ERRORS.invalidRegion);
        }
        if (params.maxSize !== undefined && (!Number.isInteger(params.maxSize) || Number(params.maxSize) <= 0 || Number(params.maxSize) > 2147483647)) {
            throw new Error(SCREENSHOT_ERRORS.invalidSize);
        }
        const capture: Record<string, unknown> = {region};
        if (params.maxSize !== undefined) {
            capture.maxSize = params.maxSize;
        }
        if (params.projectId !== undefined) {
            capture.projectId = params.projectId;
        }
        if (region === "game") {
            return capture;
        }
        if (typeof params.projectId !== "string" || !params.projectId.trim()) {
            throw new Error(SCREENSHOT_ERRORS.missingProject);
        }

        const response = await this.sendCommand("effect_view_state", {projectId: params.projectId}, target) as {
            ok?: boolean;
            error?: { message?: string };
            data?: {
                active?: boolean;
                embedded?: boolean;
                captureSource?: string;
                guiScale?: number;
                captureRegions?: Record<string, { x: number; y: number; width: number; height: number } | null>;
            };
        };
        if (response.ok !== true) {
            throw new Error(response.error?.message ?? SCREENSHOT_ERRORS.unavailableView);
        }
        const data = response.data;
        const bounds = data?.captureRegions?.[region];
        const source = data?.captureSource ?? (data?.embedded ? "game_window" : undefined);
        if (data?.active !== true || (source !== "game_window" && source !== "editor_window") || !bounds) {
            throw new Error(SCREENSHOT_ERRORS.hiddenView);
        }
        if (![bounds.x, bounds.y, bounds.width, bounds.height, data.guiScale].every(value => typeof value === "number" && Number.isFinite(value))
            || bounds.x < 0 || bounds.y < 0 || bounds.width <= 0 || bounds.height <= 0 || Number(data.guiScale) <= 0) {
            throw new Error(SCREENSHOT_ERRORS.invalidBounds);
        }
        return {
            ...capture,
            captureSource: source,
            cropX: bounds.x,
            cropY: bounds.y,
            cropWidth: bounds.width,
            cropHeight: bounds.height,
            guiScale: data.guiScale
        };
    }
}
