package org.vicentric.indoorlens;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

final class DoorSearch {
    static final Findings.Box SEARCH_REGION = new Findings.Box(.16f, .10f, .84f, .90f);
    record VisibleDoor(Findings.NumberedDoor door, Findings.Box box) {}

    /** Repeating an uncertain observation does not turn it into a confirmed door. */
    record Candidate(Findings.NumberedDoor door, PreviewMotion.Sample motion, long first, long last, int hits) {
        static Candidate observe(Candidate previous, Findings.NumberedDoor door,
                PreviewMotion.Sample motion, long capturedAt, DoorIdentities.Projection project) {
            if (previous != null && capturedAt <= previous.last) return previous;
            if (door == null) return previous != null && capturedAt - previous.last <= 650 ? previous : null;
            if (previous != null && capturedAt - previous.last <= 650
                    && previous.door.number() == door.number()) {
                var expected = project.map(previous.door.hit().box(), previous.motion, motion);
                if (expected != null && expected.iou(door.hit().box()) >= .55f) {
                    return new Candidate(door, motion, previous.first, capturedAt, previous.hits + 1);
                }
            }
            return new Candidate(door, motion, capturedAt, capturedAt, 1);
        }

        boolean repeated() { return hits >= 3 && last - first >= 280; }
    }

    static List<VisibleDoor> visibleDoors(List<Findings.NumberedDoor> doors,
            Function<Findings.ObjectHit, Findings.Box> project, boolean allowTentative) {
        var visible = new ArrayList<VisibleDoor>();
        for (var door : doors) {
            if (door.hit().held() || (door.hit().tentative() && !allowTentative)) continue;
            var box = project.apply(door.hit());
            if (box != null && box.width() > .01f && box.height() > .01f
                    && Findings.inView(box)) visible.add(new VisibleDoor(door, box));
        }
        visible.sort(Comparator.comparing((VisibleDoor door) -> door.door().hit().tentative())
            .thenComparingDouble(door -> Math.abs(door.box().x() - .5f)));
        return visible;
    }

    static String describe(List<VisibleDoor> visible) {
        var phrases = new ArrayList<String>();
        for (var item : visible) {
            var door = item.door();
            String name = door.hit().tentative() ? "Possible door" : "Door";
            if (visible.size() > 1 && door.number() > 0) name += " " + door.number();
            phrases.add(name + " " + Findings.direction(item.box()) + ".");
            if (phrases.size() == 3) break;
        }
        if (visible.size() > 3) phrases.add("More doors in view.");
        return String.join(" ", phrases);
    }

    static Findings.ObjectHit fromCrop(Findings.ObjectHit hit, Findings.Box region, int width, int height) {
        var local = hit.box();
        if (hit.score() < .46f || local.left() <= .025f || local.top() <= .025f
                || local.right() >= .975f || local.bottom() >= .975f) return null;
        var box = new Findings.Box(region.left() + local.left() * region.width(),
            region.top() + local.top() * region.height(), region.left() + local.right() * region.width(),
            region.top() + local.bottom() * region.height());
        if (box.height() < .16f || box.height() * height < 1.45f * box.width() * width) return null;
        return new Findings.ObjectHit(hit.label(), hit.score(), box, false, true);
    }

    static Findings.ObjectHit signTarget(List<Findings.ObjectHit> objects) {
        return objects.stream().filter(hit -> hit.isDoor() && !hit.held() && !hit.tentative())
            .filter(hit -> hit.box().left() <= .57f && hit.box().right() >= .43f)
            .min(Comparator.comparingDouble(hit -> Math.abs(hit.box().x() - .5f)))
            .orElse(null);
    }

    static Findings.Box signRegion(Findings.Box door) {
        return new Findings.Box(Findings.clip(door.left() - .25f * door.width()),
            Findings.clip(door.top() - .18f * door.height()),
            Findings.clip(door.right() + .25f * door.width()),
            Findings.clip(door.top() + .72f * door.height()));
    }

    static String unambiguousSign(List<String> blocks) {
        String candidate = "";
        for (String block : blocks) {
            String text = block.replaceAll("\\s+", " ").trim();
            if (text.isEmpty()) continue;
            if (!candidate.isEmpty() && !candidate.equalsIgnoreCase(text)) return "";
            candidate = text;
        }
        return candidate.length() <= 180 ? candidate : "";
    }
}
