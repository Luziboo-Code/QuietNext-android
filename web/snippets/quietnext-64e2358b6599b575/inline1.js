
export function qn_sync_http(method, url, headers_json, body) {
  if (window.__qnHttp) return window.__qnHttp(method, url, headers_json, body);
  const init = { method: method, headers: JSON.parse(headers_json), body: body.length ? body : undefined };
  return fetch(url, init).then(async r => ({
    status: r.status,
    body: new Uint8Array(await r.arrayBuffer()),
  }));
}
