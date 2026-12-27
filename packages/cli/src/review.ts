import { reviewTarget, type ReviewTarget } from "@cordiact/agent";

export function reviewArgs(
  input: string,
  base?: string,
  commit?: string,
  title?: string,
): ReviewTarget {
  if (base != null) return reviewTarget({ type: "baseBranch", branch: base });
  if (commit != null)
    return reviewTarget({ type: "commit", sha: commit, title });
  return input.trim()
    ? reviewTarget({ type: "custom", instructions: input })
    : { type: "uncommittedChanges" };
}

export function slashReview(input: string) {
  const rest = input.trim().slice("/review".length).trim();
  if (rest === "--uncommitted") return reviewArgs("");
  if (/^--base(\s|$)/.test(rest)) return reviewArgs("", rest.slice(6));
  if (/^--commit(\s|$)/.test(rest))
    return reviewArgs("", undefined, rest.slice(8));
  return reviewArgs(rest);
}
