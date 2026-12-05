#!/usr/bin/env python3
"""Instance generator for the Hamiltonian-cycle enumeration benchmark (hamilton).

A random undirected graph with n vertices and m edges that contains a PLANTED Hamiltonian cycle (a random
permutation closed into a cycle), plus m - n random extra edges. Each undirected edge is written in both
directions, so every undirected cycle is found twice (once per direction). Pure random G(n, m) at this density
is trivially non-Hamiltonian (degree-1 vertices); the planted cycle keeps the instance solvable and the extra
edges make finding (and enumerating) cycles search-hard.

Usage: gen_hc.py <n> <m> <seed>   (writes the facts to stdout)
"""
import random
import sys

n, m, seed = int(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3])
rnd = random.Random(seed)
perm = list(range(1, n + 1))
rnd.shuffle(perm)
edges = {(min(a, b), max(a, b)) for a, b in zip(perm, perm[1:] + perm[:1])}
while len(edges) < m:
    a, b = rnd.randint(1, n), rnd.randint(1, n)
    if a != b:
        edges.add((min(a, b), max(a, b)))
print(f"% hamilton instance n={n} m={m} seed={seed} (planted cycle)")
print("start(1).")
print(" ".join(f"v({i})." for i in range(1, n + 1)))
for a, b in sorted(edges):
    print(f"e({a},{b}). e({b},{a}).")
