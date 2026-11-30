import { fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { MediaPreview } from "./MediaPreview";

describe("authenticated session media", () => {
  beforeEach(() => { localStorage.setItem("da_access_token", "synthetic-media-token"); });
  afterEach(() => { localStorage.removeItem("da_access_token"); });

  it("authenticates both the thumbnail and lightbox original without changing their media type", () => {
    render(<MediaPreview sessionId="session-media" media={[{
      mediaId: "image-media", fileName: "synthetic.png", mimeType: "image/png", size: 12,
    }]} />);
    const thumbnail = screen.getByRole("img", { name: "synthetic.png" });
    const thumbnailUrl = new URL(thumbnail.getAttribute("src")!, window.location.origin);
    expect(thumbnailUrl.searchParams.get("token")).toBe("synthetic-media-token");
    expect(thumbnailUrl.searchParams.get("type")).toBe("thumbnail");
    fireEvent.click(thumbnail);
    const urls = screen.getAllByRole("img", { name: "synthetic.png" }).map(image => new URL(image.getAttribute("src")!, window.location.origin));
    expect(urls.some(url => url.searchParams.get("type") === "original" && url.searchParams.get("token") === "synthetic-media-token")).toBe(true);
  });
});
