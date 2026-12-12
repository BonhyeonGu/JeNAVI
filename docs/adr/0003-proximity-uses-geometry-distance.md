# Proximity uses minimum distance between geometries

Proximity measures the straight-line distance between the nearest parts of the origin and target geometries. A light beside the end of a long door can be close to the door even when their centres are far apart. Measuring the nearest parts gives the same distance when the origin and target are swapped.

In 2D, a room origin gives 0 m for openings that touch its walls, so several windows can share the same distance. Results break ties with the distance between representative geometry envelope centres, reported as `centerDistance`, followed by IDs. In 3D, the origin must have point geometry and the distances use stored heights.
