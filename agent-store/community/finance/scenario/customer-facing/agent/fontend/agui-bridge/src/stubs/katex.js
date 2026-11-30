/** Banking chat does not need KaTeX math fonts/runtime. */
export default {
  renderToString(tex) {
    return String(tex ?? "");
  },
  render() {}
};
export function renderToString(tex) {
  return String(tex ?? "");
}
export function render() {}
