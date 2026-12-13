// A cursor separates eligible and hidden thresholds for this map instance.
export class MarkerZoomIndex {
  private levels: number[] = [];
  private groups: Map<number, Set<string>> = new Map();
  private cursor: number = 0;
  zoom: number = Number.NEGATIVE_INFINITY;

  isEmpty(): boolean { return this.levels.length === 0; }

  private lowerBound(level: number): number {
    let low = 0;
    let high = this.levels.length;
    while (low < high) {
      const mid = Math.floor((low + high) / 2);
      if (this.levels[mid] < level) low = mid + 1;
      else high = mid;
    }
    return low;
  }

  insert(id: string, level: number): void {
    let group = this.groups.get(level);
    if (!group) {
      this.levels.splice(this.lowerBound(level), 0, level);
      if (level <= this.zoom) this.cursor++;
      group = new Set<string>();
      this.groups.set(level, group);
    }
    group.add(id);
  }

  remove(id: string, level: number): void {
    const group = this.groups.get(level);
    if (!group) return;
    group.delete(id);
    if (group.size === 0) {
      this.groups.delete(level);
      this.levels.splice(this.lowerBound(level), 1);
      if (level <= this.zoom) this.cursor--;
    }
  }

  move(value: number, apply: (id: string, eligible: boolean) => void): void {
    if (!Number.isFinite(value)) return;
    this.zoom = value;
    while (this.cursor < this.levels.length && this.levels[this.cursor] <= value) {
      const level = this.levels[this.cursor++];
      this.groups.get(level)?.forEach((id: string) => apply(id, true));
    }
    while (this.cursor > 0 && this.levels[this.cursor - 1] > value) {
      const level = this.levels[--this.cursor];
      this.groups.get(level)?.forEach((id: string) => apply(id, false));
    }
  }
}
