queen(X,Y) :- cell(X,Y), not nqueen(X,Y).
nqueen(X,Y) :- cell(X,Y), not queen(X,Y).
:- target(X,Y,X2,Y2,D), attack(X2,Y2,D), queen(X2,Y2).
:- rowreq(Y), not queen(1,Y), not attack(1,Y,h).
:- colreq(X), not queen(X,1), not attack(X,1,v).
