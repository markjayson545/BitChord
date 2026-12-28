/**
 * Rewrites Google thumbnail URLs to the size actually rendered, instead of
 * always downloading the server's 544px (or larger) original. Non-Google
 * URLs (e.g. i.ytimg.com) are returned unchanged.
 */
export function sizedThumb(url: string | undefined, width: number): string | undefined {
  if (!url) return undefined;
  if (/=w\d+-h\d+/.test(url)) {
    return url.replace(/=w\d+-h\d+/, `=w${width}-h${width}`);
  }
  if (/=s\d+(?:-[a-z0-9-]+)?$/i.test(url)) {
    return url.replace(/=s\d+(?:-[a-z0-9-]+)?$/i, `=s${width}`);
  }
  return url;
}
