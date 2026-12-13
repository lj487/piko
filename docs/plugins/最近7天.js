// 最近添加只看 7 天以内加进来的。
function recentAdded(items) {
  var cutoff = new Date(Date.now() - 7 * 24 * 3600 * 1000).toISOString().slice(0, 10);
  return items
    .filter(function (v) { return !v.created || v.created.slice(0, 10) >= cutoff; })
    .map(function (v) { return v.id; });
}
