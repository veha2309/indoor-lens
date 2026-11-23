package org.vicentric.indoorlens;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

final class Findings {
    static final int MAX_OBJECTS = 12;
    private static final String[] LABELS = {
        "Door", "Door", "Door", "Chair", "Table", "Couch", "Cabinet",
        "Refrigerator", "Window", "Pole", "Stairs", "Ramp"
    };
    private static final String[] DOOR_LABELS = {"Door", null, null, null};

    record Box(float left, float top, float right, float bottom) {
        float width() { return right - left; }
        float height() { return bottom - top; }
        float x() { return (left + right) / 2; }
        float y() { return (top + bottom) / 2; }
        boolean centersClose(Box other) {
            return Math.abs(x() - other.x()) < .22f * Math.min(width(), other.width())
                && Math.abs(y() - other.y()) < .22f * Math.min(height(), other.height());
        }
        float overlapWidth(Box other) {
            return Math.max(0, Math.min(right, other.right) - Math.max(left, other.left));
        }
        float intersection(Box other) {
            return overlapWidth(other) * Math.max(0, Math.min(bottom, other.bottom) - Math.max(top, other.top));
        }
        float area() { return width() * height(); }
        float iou(Box other) {
            float overlap = intersection(other);
            return overlap / (area() + other.area() - overlap);
        }
        Box union(Box other) {
            return new Box(Math.min(left, other.left), Math.min(top, other.top),
                Math.max(right, other.right), Math.max(bottom, other.bottom));
        }
    }
    record ObjectHit(String label, float score, Box box, boolean held, boolean tentative) {
        ObjectHit(String label, float score, Box box) { this(label, score, box, false, false); }
        ObjectHit(String label, float score, Box box, boolean held) { this(label, score, box, held, false); }
        boolean isDoor() { return "Door".equals(label); }
        String displayLabel() { return tentative ? "Possible door" : label; }
    }
    record TextHit(String text, Box box) {}
    /** Matching supplies identity only. Detector objects and their geometry stay intact. */
    static Scene labelDoors(Scene scene, java.util.function.Function<ObjectHit, String> recognize) {
        var names = new HashMap<ObjectHit, String>();
        for (var hit : scene.objects()) {
            if (!hit.isDoor() || hit.held()) continue;
            String name = recognize.apply(hit);
            if (name != null && !name.isBlank()) names.put(hit, name);
        }
        return new Scene(scene.objects(), scene.text(), scene.objectsOk(), scene.ocrOk(), names);
    }

    record Scene(List<ObjectHit> objects, List<TextHit> text, boolean objectsOk, boolean ocrOk,
                 Map<ObjectHit, String> savedNames) {
        Scene(List<ObjectHit> objects, List<TextHit> text, boolean objectsOk, boolean ocrOk) {
            this(objects, text, objectsOk, ocrOk, java.util.Collections.emptyMap());
        }
    }
    record NumberedDoor(int number, ObjectHit hit, String sign, String savedName) {
        String name() { return savedName.isEmpty() ? (number > 0 ? "Door " + number : "Door") : savedName; }
        String possibleName() { return number > 0 ? "Possible door " + number : "Possible door"; }
        String overlayLabel() {
            return (savedName.isEmpty() && hit.tentative() ? possibleName() : name())
                + (sign.isEmpty() ? "" : " · " + sign);
        }
    }

    static List<ObjectHit> decode(float[][] output, float padX, float padY, float width, float height) {
        return decode(output, padX, padY, width, height, LABELS, .40f);
    }

    static List<ObjectHit> decodeDoors(float[][] output, float padX, float padY, float width, float height) {
        return decodeDoors(output,padX,padY,width,height,.36f);
    }

    static List<ObjectHit> decodeDoors(float[][] output,float padX,float padY,float width,float height,float minimum) {
        return decode(output,padX,padY,width,height,DOOR_LABELS,minimum);
    }

    private static List<ObjectHit> decode(float[][] output, float padX, float padY, float width, float height,
                                          String[] labels, float minimumScore) {
        if (output.length != labels.length + 4) throw new IllegalArgumentException("Unexpected model output");
        var candidates = new ArrayList<ObjectHit>();
        for (int i = 0; i < output[0].length; i++) {
            int best = 0;
            for (int c = 1; c < labels.length; c++) {
                if (output[c + 4][i] > output[best + 4][i]) best = c;
            }
            float score = output[best + 4][i];
            boolean navigationDoor = labels == LABELS && "Door".equals(labels[best]);
            float threshold = navigationDoor ? .30f : minimumScore;
            if (labels[best] == null || !(score >= threshold)) continue;
            float x = output[0][i] - padX, y = output[1][i] - padY;
            float w = output[2][i] / 2, h = output[3][i] / 2;
            Box box = new Box(clip((x - w) / width), clip((y - h) / height),
                clip((x + w) / width), clip((y + h) / height));
            if (box.width() > .015f && box.height() > .015f) {
                candidates.add(new ObjectHit(labels[best], score, box, false,
                    navigationDoor && score < minimumScore));
            }
        }
        return selectObjects(candidates);
    }

    private static List<ObjectHit> selectObjects(List<ObjectHit> candidates) {
        candidates.sort(Comparator.comparing(ObjectHit::isDoor).reversed()
            .thenComparing(Comparator.comparingDouble(ObjectHit::score).reversed()));
        var results = new ArrayList<ObjectHit>();
        for (var candidate : candidates) {
            if (results.stream().noneMatch(hit -> hit.label().equals(candidate.label())
                    && hit.box().centersClose(candidate.box()) && hit.box().iou(candidate.box()) > .45f)) {
                if ("Cabinet".equals(candidate.label())) {
                    mergeCabinet(results, candidate);
                } else if (results.size() < MAX_OBJECTS) {
                    results.add(candidate);
                }
            }
        }
        return results;
    }

    private static void mergeCabinet(List<ObjectHit> results, ObjectHit candidate) {
        Box cabinet = candidate.box();
        float score = candidate.score();
        // Drawers in the same cabinet usually share a column and meet vertically.
        for (int i = 0; i < results.size();) {
            var other = results.get(i);
            if ("Cabinet".equals(other.label()) && sameCabinet(cabinet, other.box())) {
                cabinet = cabinet.union(other.box());
                score = Math.max(score, other.score());
                results.remove(i);
                i = 0;
            } else {
                i++;
            }
        }
        if (results.size() < MAX_OBJECTS) results.add(new ObjectHit("Cabinet", score, cabinet));
    }

    private static boolean sameCabinet(Box a, Box b) {
        if (a.intersection(b) >= .86f * Math.min(a.area(), b.area())) return true;
        float narrower = Math.min(a.width(), b.width());
        float wider = Math.max(a.width(), b.width());
        float verticalGap = Math.max(a.top(), b.top()) - Math.min(a.bottom(), b.bottom());
        return narrower >= .65f * wider && a.overlapWidth(b) >= .8f * wider
            && verticalGap <= .25f * Math.min(a.height(), b.height());
    }

    static List<ObjectHit> withDoorDetections(List<ObjectHit> primary, List<ObjectHit> extraDoors) {
        var results = new ArrayList<ObjectHit>(primary);
        for (var door : extraDoors) {
            boolean overlapsExisting = results.stream().anyMatch(hit -> {
                if (hit.isDoor()) return hit.box().iou(door.box()) > .30f;
                return ("Cabinet".equals(hit.label()) || "Refrigerator".equals(hit.label()))
                    && hit.box().intersection(door.box()) >= .55f * door.box().area();
            });
            if (!overlapsExisting) {
                results.add(new ObjectHit(door.label(), door.score(), door.box(), false, true));
            }
        }
        results.sort(Comparator.comparing(ObjectHit::isDoor).reversed());
        return new ArrayList<>(results.subList(0, Math.min(MAX_OBJECTS, results.size())));
    }

    static boolean isElevation(ObjectHit hit) {
        return "Stairs".equals(hit.label()) || "Ramp".equals(hit.label());
    }

    static List<ObjectHit> recoverDoorCandidates(List<ObjectHit> main, List<ObjectHit> standard,
            List<ObjectHit> alternate, int width, int height) {
        var recovered = new ArrayList<ObjectHit>();
        for (var candidate : alternate) {
            var box = candidate.box();
            if (box.height() < .16f || box.height()*height < 1.55f*box.width()*width) continue;
            boolean agreesWithMain = main.stream().anyMatch(hit -> hit.isDoor()
                && hit.box().iou(box)>=.62f);
            boolean agreesAcrossShapes = standard.stream().anyMatch(hit -> hit.box().iou(box)>=.65f
                && Math.max(hit.score(),candidate.score())>=.27f);
            if (candidate.score()>=.46f || agreesWithMain || agreesAcrossShapes) recovered.add(candidate);
        }
        return recovered;
    }

    static boolean uprightElevation(ObjectHit hit,int width,int height) {
        return isElevation(hit) && hit.box().height()*height > 1.7f*hit.box().width()*width;
    }

    static List<ObjectHit> resolveDoorConflicts(List<ObjectHit> hits, int frameWidth, int frameHeight) {
        var result = new ArrayList<ObjectHit>();
        for (var hit : hits) {
            if (uprightElevation(hit,frameWidth,frameHeight) && hits.stream().anyMatch(door -> door.isDoor()
                    && door.box().iou(hit.box()) >= .52f)) continue;
            result.add(hit);
        }
        return result;
    }

    static List<String> otherObjectCounts(Scene scene) {
        return otherObjectCounts(scene.objects());
    }

    private static List<String> otherObjectCounts(List<ObjectHit> objects) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var hit : objects) {
            if (!hit.isDoor()) counts.merge(hit.label(), 1, Integer::sum);
        }
        var labels = new ArrayList<String>();
        counts.forEach((label, count) -> {
            String plural = switch (label) {
                case "Stairs" -> "sets of stairs";
                case "Couch" -> "couches";
                default -> label.toLowerCase(java.util.Locale.ROOT) + "s";
            };
            labels.add(count == 1 ? label : count + " " + plural);
        });
        return labels;
    }

    // A text block can be inside, above, or beside a single door. Treat competing doors
    // as ambiguous and keep the text in the general OCR results.
    static Map<TextHit, ObjectHit> nearbyText(Scene scene) {
        Map<TextHit, ObjectHit> result = new HashMap<>();
        for (var text : scene.text()) {
            ObjectHit match = null;
            int bestRank = 0;
            boolean ambiguous = false;
            for (var door : scene.objects()) {
                if (!door.isDoor()) continue;
                var box = door.box();
                float x = text.box().x(), y = text.box().y();
                if (x < box.left() - .22f * box.width() || x > box.right() + .22f * box.width()
                    || y < box.top() - .18f * box.height() || y > box.top() + .85f * box.height()) continue;
                boolean horizontallyInside = x >= box.left() && x <= box.right();
                int rank = horizontallyInside && y >= box.top() ? 3 : horizontallyInside ? 2 : 1;
                if (rank > bestRank) {
                    match = door;
                    bestRank = rank;
                    ambiguous = false;
                } else if (rank == bestRank) {
                    ambiguous = true;
                }
            }
            if (match != null && !ambiguous && !match.held()
                    && (!match.tentative() || bestRank >= 2)) result.put(text, match);
        }
        return result;
    }

    static String spokenSummary(Scene scene) {
        var nearby = nearbyText(scene);
        return spokenSummary(scene, numberedDoors(scene, nearby), false, (box, held) -> box);
    }

    static String spokenSummary(Scene scene, List<NumberedDoor> doors, boolean textPending,
                                BiFunction<Box, Boolean, Box> project) {
        return spokenSummary(scene, doors, textPending, true, project);
    }

    static String spokenObjects(Scene scene, List<NumberedDoor> doors, BiFunction<Box, Boolean, Box> project) {
        return spokenSummary(scene, doors, false, false, project);
    }

    private static String spokenSummary(Scene scene, List<NumberedDoor> doors, boolean textPending,
                                        boolean includeText, BiFunction<Box, Boolean, Box> project) {
        var currentDoors = new ArrayList<String>();
        var uncertainDoors = new ArrayList<String>();
        for (var door : doors) {
            var hit = door.hit();
            var box = project.apply(hit.box(), hit.held());
            if (!inView(box)) continue;
            String direction = direction(box);
            if (hit.held() || hit.tentative()) {
                String name = hit.tentative() ? door.possibleName() : door.name();
                uncertainDoors.add(name + (hit.held() ? " last seen " : " ") + direction);
                continue;
            }
            currentDoors.add(door.name() + " " + direction);
            if (includeText && !door.sign().isEmpty()) currentDoors.add("Sign reads " + door.sign());
        }
        var phrases = new ArrayList<>(currentDoors);
        var otherHits = new ArrayList<ObjectHit>();
        for (var hit : scene.objects()) {
            if (hit.isDoor() || hit.held()) continue;
            var box = project.apply(hit.box(), false);
            if (!inView(box)) continue;
            if (isElevation(hit)) {
                phrases.add("Possible " + hit.label().toLowerCase(java.util.Locale.ROOT) + " " + direction(box));
            } else {
                otherHits.add(hit);
            }
        }
        phrases.addAll(uncertainDoors);
        var otherObjects = otherObjectCounts(otherHits);
        if (!otherObjects.isEmpty()) phrases.add("Other objects in view, " + String.join(", ", otherObjects));
        if (phrases.isEmpty()) {
            phrases.add(scene.objectsOk() ? "No clear objects in view" : "Object scan unavailable");
        }
        if (!includeText) return String.join(". ", phrases) + ".";
        var visibleText = new ArrayList<TextHit>();
        for (var hit : scene.text()) {
            if (inView(project.apply(hit.box(), false))) visibleText.add(hit);
        }
        String otherText = readText(visibleText, nearbyText(scene), null);
        if (!otherText.isEmpty()) phrases.add("Text in view reads " + otherText);
        else if (textPending) phrases.add("Checking for text");
        else if (!scene.ocrOk()) phrases.add("Text scan unavailable");
        return String.join(". ", phrases) + ".";
    }

    static boolean inView(Box box) {
        return box != null && box.right() > 0 && box.left() < 1 && box.bottom() > 0 && box.top() < 1;
    }

    static String direction(Box box) {
        float x = (clip(box.left()) + clip(box.right())) / 2;
        if (x < .38f) return "on the left";
        if (x > .62f) return "on the right";
        return "in the center";
    }

    static List<NumberedDoor> numberedDoors(Scene scene, Map<TextHit, ObjectHit> nearby) {
        var visible = new ArrayList<ObjectHit>();
        for (var object : scene.objects()) if (object.isDoor()) visible.add(object);
        visible.sort(Comparator.comparingDouble((ObjectHit hit) -> hit.box().x())
            .thenComparingDouble(hit -> hit.box().y())
            .thenComparingDouble(hit -> hit.box().left())
            .thenComparingDouble(hit -> hit.box().top()));
        var numbered = new ArrayList<NumberedDoor>();
        for (var door : visible) {
            numbered.add(new NumberedDoor(numbered.size() + 1, door, readText(scene.text(), nearby, door),
                scene.savedNames().getOrDefault(door, "")));
        }
        return numbered;
    }

    static String readText(List<TextHit> blocks, Map<TextHit, ObjectHit> nearby, ObjectHit door) {
        var phrases = new LinkedHashSet<String>();
        for (var block : blocks) {
            if (!Objects.equals(nearby.get(block), door)) continue;
            phrases.add(block.text());
            if (phrases.size() == 3) break;
        }
        String text = String.join(", ", phrases);
        return text.length() > 180 ? text.substring(0, 179) + "…" : text;
    }

    static float clip(float value) { return Math.max(0, Math.min(1, value)); }
}
