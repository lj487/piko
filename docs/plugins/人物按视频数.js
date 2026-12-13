// 人物墙：收藏的照旧在前，其余按视频多少排，一样多的按名字。
function sortPeople(people) {
  return people.slice().sort(function (a, b) {
    if (a.favourite !== b.favourite) return a.favourite ? -1 : 1;
    if (a.count !== b.count) return b.count - a.count;
    return a.name < b.name ? -1 : (a.name > b.name ? 1 : 0);
  }).map(function (p) { return p.id; });
}
