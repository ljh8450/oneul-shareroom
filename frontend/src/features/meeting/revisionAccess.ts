// The page and its attachment list refresh independently when a phone resumes.
// Keep an open review hidden until both finish, unless this version has lost access.
export function revisionAccess(pageChecking: boolean, filesChecking: boolean, enabled: boolean, current: boolean) {
  const checking = filesChecking || (pageChecking && current);
  return { checking, verified: !checking && enabled && current };
}
