{-# LANGUAGE GHC2024           #-}
{-# LANGUAGE OverloadedStrings #-}
{-# LANGUAGE QuasiQuotes       #-}
{-# LANGUAGE TemplateHaskell   #-}

-- | The ihp-router route table for "Todo.Controller".
--
-- Kept separate from "Todo.Controller" so editing a view does not re-run the
-- routes splice: this module depends only on the route constructors and
-- ihp-router, not on "Todo.View".
module Todo.Route
  ( TodoRoute (..)
  , todoRouteTrie
  ) where

import Network.HTTP.Types (StdMethod (..))
import Network.Wai (Application)

import IHP.Router.Trie (RouteTrie)
import IHP.Router.WAI (HasPath (..), UrlCapture (..), routes)

data TodoRoute
  = TodosPageAction
  | TodoListAction
  | AddTodoAction
  | ClearTodosAction
  | ToggleAllTodosAction
  | ToggleTodoAction { todoId :: Integer }
  | DeleteTodoAction { todoId :: Integer }
  | EditTodoAction { todoId :: Integer }
  | UpdateTodoAction { todoId :: Integer }
  deriving (Eq, Show)

$(pure []) -- declaration-group boundary

[routes|
GET /app/todos                    TodosPageAction
GET /app/todos/list               TodoListAction
POST /app/todos                   AddTodoAction
POST /app/todos/clear             ClearTodosAction
POST /app/todos/toggle-all        ToggleAllTodosAction
PATCH /app/todos/{todoId}         ToggleTodoAction { todoId = #todoId }
DELETE /app/todos/{todoId}        DeleteTodoAction { todoId = #todoId }
GET /app/todos/{todoId}/edit      EditTodoAction { todoId = #todoId }
PUT /app/todos/{todoId}           UpdateTodoAction { todoId = #todoId }
|]

todoRouteTrie :: (TodoRoute -> Application) -> RouteTrie
