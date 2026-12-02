reachable(X,Y) :- keep(X,Y).
reachable(X,98) :- reachable(X,Z), reachable(Z,98).
