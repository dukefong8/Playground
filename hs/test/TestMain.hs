module TestMain (main) where

import Test.Tasty (testGroup)

import Todo.Test (tasty, testDB, testRoute, testRouteServant)

main :: IO ()
main = tasty (testGroup "all" [testDB, testRoute, testRouteServant])
