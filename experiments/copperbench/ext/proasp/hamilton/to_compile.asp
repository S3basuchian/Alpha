in(X,Y) :- e(X,Y), not out(X,Y).
out(X,Y) :- e(X,Y), not in(X,Y).
:- in(X,Y), in(X,Z), Y < Z.
:- in(X,Y), in(Z,Y), X < Z.
hasout(X) :- in(X,Y).
:- v(X), not hasout(X).
hasin(Y) :- in(X,Y).
:- v(Y), not hasin(Y).
:- v(X), not reached(X).
differs(K) :- fe(K,X,Y), not in(X,Y).
:- forb(K), not differs(K).
