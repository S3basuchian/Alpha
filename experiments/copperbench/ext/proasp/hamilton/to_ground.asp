reach(X,Z) :- start(X), zero(Z).
reach(Y,J) :- reach(X,I), in(X,Y), succ(I,J).
reached(Y) :- reach(Y,I).
