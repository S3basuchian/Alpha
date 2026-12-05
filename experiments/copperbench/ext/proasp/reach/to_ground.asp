reachable(V) :- start(V).
reachable(V) :- reachable(U), edge(U,V).
