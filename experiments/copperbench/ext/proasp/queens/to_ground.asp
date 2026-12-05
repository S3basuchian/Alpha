attack(X2,Y2,D) :- target(X,Y,X2,Y2,D), queen(X,Y).
attack(X2,Y2,D) :- target(X,Y,X2,Y2,D), attack(X,Y,D).
