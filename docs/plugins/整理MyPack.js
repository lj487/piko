// 「我的」里加一个按钮：把 My Pack 里认得出番号的视频放进 /日本番号/<厂牌>。点了先给你看要动哪些，点「照做」才动。
function actions() {
  return [{ id: 'pack', title: '整理 My Pack', description: '认得出番号的放进日本番号' }];
}

function run(input) {
  return input.videos
    .filter(function (v) { return (v.path === '/My Pack' || v.path.indexOf('/My Pack/') === 0) && v.code; })
    .map(function (v) { return { op: 'move', id: v.id, to: '/日本番号/' + v.code.split('-')[0] }; });
}
