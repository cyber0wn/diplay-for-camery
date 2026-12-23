import { describe, expect, it } from "vitest";
import {
  evaluateSecurity,
  parseSecurityCatalog,
  type SecurityCatalog,
  type SecurityEvidence,
} from "../functions/_shared/security-policies";

const notice = {
  id: "official-warning",
  title: "检测到非官方版本",
  message: "请从官方网站获取正式版本。",
  severity: "warning",
  display: "ONCE_PER_DAY",
  dismissible: true,
  action: {
    label: "访问官方网站",
    url: "https://diplay.mgulu.com",
  },
};

function catalog(input: Record<string, unknown>): SecurityCatalog {
  const parsed = parseSecurityCatalog({
    enabled: true,
    notices: [notice],
    rules: [],
    ...input,
  }, 1, "2026-12-02T00:00:00.000Z");
  if (!parsed) throw new Error("test catalog is invalid");
  return parsed;
}

function evidence(overrides: Partial<SecurityEvidence> = {}): SecurityEvidence {
  return {
    clientId: "test-client",
    channel: "beta",
    versionCode: 5006,
    trust: "untrusted",
    reasons: ["certificate_mismatch"],
    ...overrides,
  };
}

describe("security policy evaluation", () => {
  it("uses union semantics within a condition and intersection semantics across conditions", () => {
    const policy = catalog({
      rules: [{
        id: "block-untrusted",
        name: "阻断非官方构建",
        enabled: true,
        priority: 100,
        conditions: {
          trustStates: ["official", "untrusted"],
          reasons: ["certificate_mismatch", "signature_invalid"],
          channels: ["beta"],
          minVersionCode: 5000,
        },
        blockUpdates: true,
        noticeId: notice.id,
      }],
    });

    const matched = evaluateSecurity(policy, evidence());
    expect(matched.blocked).toBe(true);
    expect(matched.notice?.id).toBe(notice.id);
    expect(matched.matchedRule?.id).toBe("block-untrusted");

    expect(evaluateSecurity(policy, evidence({ channel: "stable" })).matchedRule).toBeNull();
    expect(evaluateSecurity(policy, evidence({ versionCode: 4999 })).matchedRule).toBeNull();
    expect(evaluateSecurity(policy, evidence({ reasons: ["apk_hash_mismatch"] })).matchedRule).toBeNull();
  });

  it("uses the highest-priority matching rule", () => {
    const policy = catalog({
      rules: [
        {
          id: "warn-first",
          name: "仅告警",
          enabled: true,
          priority: 200,
          conditions: { trustStates: ["untrusted"] },
          blockUpdates: false,
          noticeId: notice.id,
        },
        {
          id: "block-second",
          name: "阻断",
          enabled: true,
          priority: 100,
          conditions: { trustStates: ["untrusted"] },
          blockUpdates: true,
          noticeId: notice.id,
        },
      ],
    });

    const decision = evaluateSecurity(policy, evidence());
    expect(decision.matchedRule?.id).toBe("warn-first");
    expect(decision.blocked).toBe(false);
    expect(decision.notice?.id).toBe(notice.id);
  });

  it("does nothing while the catalog is disabled", () => {
    const policy = catalog({
      enabled: false,
      rules: [{
        id: "block-untrusted",
        name: "阻断非官方构建",
        enabled: true,
        priority: 100,
        conditions: { trustStates: ["untrusted"] },
        blockUpdates: true,
        noticeId: notice.id,
      }],
    });

    expect(evaluateSecurity(policy, evidence())).toEqual({
      blocked: false,
      notice: null,
      matchedRule: null,
    });
  });

  it("rejects unsafe notice links and orphan notice references", () => {
    expect(parseSecurityCatalog({
      enabled: true,
      notices: [{ ...notice, action: { label: "官网", url: "http://diplay.mgulu.com" } }],
      rules: [],
    }, 1)).toBeNull();
    expect(parseSecurityCatalog({
      enabled: true,
      notices: [{ ...notice, action: { label: "官网", url: "https://mgulu.com.evil.example" } }],
      rules: [],
    }, 1)).toBeNull();
    expect(parseSecurityCatalog({
      enabled: true,
      notices: [],
      rules: [{
        id: "missing-notice",
        name: "引用不存在文案",
        enabled: true,
        priority: 1,
        conditions: { trustStates: ["untrusted"] },
        blockUpdates: true,
        noticeId: "not-found",
      }],
    }, 1)).toBeNull();
  });
});
