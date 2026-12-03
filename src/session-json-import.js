// Keep a selected document available until its pending review can be resolved.
export function handleSessionJsonResult(result, { importText, notice, error }) {
  if (!result?.id) return false;
  switch (result.status) {
    case 'ready':
      try {
        return importText(result.text, result.id);
      } catch (failure) {
        error(failure.message || 'Unable to import this file.');
        return true;
      }
    case 'error':
      error(result.message || 'Could not read session JSON.');
      return true;
    case 'cancelled':
      notice('Import cancelled.');
      return true;
    default:
      return false;
  }
}
